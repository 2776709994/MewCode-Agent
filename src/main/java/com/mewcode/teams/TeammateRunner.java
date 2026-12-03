// 来源：公众号@小林coding
// 后端八股网站：xiaolincoding.com
// Agent网站：xiaolinnote.com
// 简历模版：jianli.xiaolinnote.com

package com.mewcode.teams;

import com.mewcode.agent.AgentEvent;
import com.mewcode.tui.SpinnerVerbs;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Main loop for in-process teammates.
 */
public final class TeammateRunner {

    public static final String LEAD_NAME = "lead";
    public static final String SHUTDOWN_PREFIX = "[shutdown]";

    public static final long IDLE_POLL_MS = 500;

    private TeammateRunner() {}

    /**
     * Runs a teammate agent loop in the current thread. Blocks until shutdown
     * or context cancellation (thread interrupt).
     */
    public static void runInProcessTeammate(
            TeamManager.Team team,
            TeamManager.Member member,
            String initialPrompt,
            String addendum
    ) {
        // Create progress tracker and attach to member
        var progress = new TeammateProgress(member.getName(), team.getName(), SpinnerVerbs.random());
        member.progress = progress;

        if (addendum != null && !addendum.isEmpty()) {
            member.conv.addSystemReminder(addendum);
        }

        // Inject any pending mailbox messages
        injectPendingMessages(team, member.getName(), member.conv);

        // First turn: use initial prompt
        member.conv.addUserMessage(initialPrompt);

        // Run agent
        var agentQueue = member.agent.run(member.conv);
        TurnResult result = drainAgentEvents(agentQueue, progress);

        // Send idle notification
        if (!Thread.currentThread().isInterrupted()) team.sendMessage(member.getName(), LEAD_NAME,
                result.asNotification(member.getName()));

        // Subsequent turns: wait for mailbox messages
        while (!Thread.currentThread().isInterrupted()) {
            var next = waitForNextPromptOrShutdown(team, member.getName());
            if (next.shutdown || next.prompt == null) break;

            member.conv.addUserMessage(next.prompt);
            agentQueue = member.agent.run(member.conv);
            result = drainAgentEvents(agentQueue, progress);

            if (!Thread.currentThread().isInterrupted()) team.sendMessage(member.getName(), LEAD_NAME,
                    result.asNotification(member.getName()));
        }

        member.active = false;
        progress.setStatus("completed");
    }

    /**
     * Drains lead's mailbox across all teams, returning formatted notification strings.
     * Called by the Lead's NotificationFn each iteration.
     */
    public static List<String> drainLeadMailbox(TeamManager teamMgr) {
        if (teamMgr == null) return List.of();
        var result = new java.util.ArrayList<String>();
        for (String teamName : teamMgr.listTeams()) {
            var team = teamMgr.getTeam(teamName);
            if (team == null) continue;
            var messages = team.getMailBox().drainUnread(LEAD_NAME);
            if (messages.isEmpty()) continue;

            var sb = new StringBuilder();
            sb.append("<team-notification team=\"").append(teamName).append("\">\n");
            for (var msg : messages) {
                sb.append("from=").append(msg.from()).append(": ").append(msg.text()).append("\n");
            }
            sb.append("</team-notification>");
            result.add(sb.toString());

        }
        return result;
    }

    /**
     * Builds the system reminder addendum for a teammate.
     */
    public static String buildTeammateAddendum(String teamName, String memberName, List<String> otherMembers) {
        var sb = new StringBuilder();
        sb.append("You are a member of team \"").append(teamName).append("\". ");
        sb.append("Your name is \"").append(memberName).append("\".\n\n");
        if (otherMembers != null && !otherMembers.isEmpty()) {
            sb.append("Other team members: ").append(String.join(", ", otherMembers)).append("\n\n");
        }
        sb.append("You can communicate with teammates using the SendMessage tool.\n");
        sb.append("Messages from teammates arrive as system reminders at the start of each turn.\n");
        sb.append("When you finish your current task, simply stop calling tools — ");
        sb.append("an idle notification will be sent to the lead automatically.");
        return sb.toString();
    }

    /**
     * Injects unread mailbox messages as a system reminder.
     */
    public static void injectPendingMessages(
            TeamManager.Team team, String memberName,
            com.mewcode.conversation.ConversationManager conv
    ) {
        var messages = team.getMailBox().drainUnread(memberName);
        if (messages.isEmpty()) return;

        var sb = new StringBuilder("You have new messages:\n\n");
        for (var msg : messages) {
            sb.append("From ").append(msg.from()).append(": ").append(msg.text()).append("\n\n");
        }
        conv.addSystemReminder(sb.toString());
    }

    public static boolean isShutdownRequest(String message) {
        return message != null && message.strip().startsWith(SHUTDOWN_PREFIX);
    }

    public static String createIdleNotification(String memberName, String reason) {
        return "[idle] %s: %s (at %s)".formatted(memberName, reason,
                java.time.Instant.now().toString());
    }

    // ── Internal helpers ──────────────────────────────────────────────

    private record WaitResult(String prompt, boolean shutdown) {}

    private static WaitResult waitForNextPromptOrShutdown(TeamManager.Team team, String memberName) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(IDLE_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new WaitResult(null, true);
            }

            var messages = team.getMailBox().drainUnread(memberName);
            if (messages.isEmpty()) continue;

            for (var msg : messages) {
                if (isShutdownRequest(msg.text())) {
                    return new WaitResult(null, true);
                }
            }

            // Format as prompt
            var sb = new StringBuilder("You have new messages from your team:\n\n");
            for (var msg : messages) {
                sb.append("From ").append(msg.from()).append(": ").append(msg.text()).append("\n\n");
            }
            return new WaitResult(sb.toString(), false);
        }
        return new WaitResult(null, true);
    }

    private record TurnResult(boolean completed, String output) {
        String asNotification(String name) {
            String header = createIdleNotification(name, completed ? "completed task" : "task failed");
            return output.isBlank() ? header : header + "\n" + output;
        }
    }

    private static TurnResult drainAgentEvents(BlockingQueue<AgentEvent> source, TeammateProgress progress) {
        var text = new StringBuilder();
        try {
            while (true) {
                AgentEvent event;
                try {
                    event = source.poll(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    progress.setStatus("failed");
                    return new TurnResult(false, "Interrupted");
                }
                if (event == null) return new TurnResult(false, "No agent events arrived before the timeout");

                // Record progress from agent events
                if (event instanceof AgentEvent.StreamText chunk) {
                    if (text.length() < 6000) text.append(chunk.text(), 0, Math.min(chunk.text().length(), 6000 - text.length()));
                } else if (event instanceof AgentEvent.ToolUseEvent tue && tue.args() != null) {
                    progress.recordToolUse(tue.toolName(), tue.args());
                } else if (event instanceof AgentEvent.UsageEvent ue) {
                    progress.recordTokens(ue.inputTokens(), ue.outputTokens());
                } else if (event instanceof AgentEvent.ErrorEvent error) {
                    progress.setStatus("failed");
                    return new TurnResult(false, error.message());
                } else if (event instanceof AgentEvent.LoopComplete complete) {
                    return new TurnResult(complete.totalTurns() > 0, text.toString());
                }
            }
        } finally {
            com.mewcode.EventQueue.cancel(source);
        }
    }
}
