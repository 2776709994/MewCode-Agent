// 来源：公众号@小林coding
// 后端八股网站：xiaolincoding.com
// Agent网站：xiaolinnote.com
// 简历模版：jianli.xiaolinnote.com

package com.mewcode.tui;

import com.mewcode.MewCode;
import com.mewcode.agent.Agent;
import com.mewcode.agent.AgentEvent;
import com.mewcode.command.CommandRegistry;
import com.mewcode.config.HookConfig;
import com.mewcode.config.McpServerConfig;
import com.mewcode.config.ProviderConfig;
import com.mewcode.conversation.ConversationManager;
import com.mewcode.history.HistoryStore;
import com.mewcode.hook.HookEngine;
import com.mewcode.llm.LlmClient;
import com.mewcode.mcp.McpManager;
import com.mewcode.memory.MemoryManager;
import com.mewcode.memory.MemoryRecall;
import com.mewcode.permission.PermissionChecker;
import com.mewcode.permission.PermissionMode;
import com.mewcode.permission.PermissionResponse;
import com.mewcode.prompt.PromptBuilder;
import com.mewcode.session.SessionManager;
import com.mewcode.skill.SkillCatalog;
import com.mewcode.plan.PlanFile;
import com.mewcode.subagent.AgentTool;
import com.mewcode.subagent.SubAgentProgress;
import com.mewcode.subagent.SubAgentTaskManager;
import com.mewcode.task.TaskList;
import com.mewcode.task.TaskTools;
import com.mewcode.tool.ToolRegistry;
import com.mewcode.tool.impl.AskUserTool;
import com.mewcode.tool.impl.ToolSearchTool;
import com.mewcode.teams.TeammateProgress;
import com.mewcode.tui.dialog.PlanApprovalDialog;

import com.williamcallahan.tui4j.compat.bubbletea.Command;
import com.williamcallahan.tui4j.compat.bubbletea.KeyPressMessage;
import com.williamcallahan.tui4j.compat.bubbletea.Message;
import com.williamcallahan.tui4j.compat.bubbletea.Model;
import com.williamcallahan.tui4j.compat.bubbletea.Program;
import com.williamcallahan.tui4j.compat.bubbletea.QuitMessage;
import com.williamcallahan.tui4j.compat.bubbletea.UpdateResult;
import com.williamcallahan.tui4j.compat.bubbletea.WindowSizeMessage;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * Main TUI model for MewCode, implementing the Bubble Tea Model interface.
 * <p>
 * P1 MVP: provider selection + streaming chat.
 * Uses a simple inputBuffer with manual key handling (Textarea component deferred to P3).
 */
public class MewCodeModel implements Model {


    private static final Duration POLL_INTERVAL = Duration.ofMillis(50);

    // ── Provider selection ───────────────────────────────────────────────
    private final List<ProviderConfig> providers;
    private final List<McpServerConfig> mcpServers;
    private final List<HookConfig> hookConfigs;
    private HookEngine hookEngine;
    private int providerCursor;
    private ProviderConfig selectedProvider;

    // ── Core state ──────────────────────────────────────────────────────
    private AppState state;
    private LlmClient client;
    private ConversationManager conversation;
    private Agent agent;
    private ToolRegistry registry;
    private PermissionChecker permChecker;

    // ── Chat display ────────────────────────────────────────────────────
    private final List<ChatMessage> chatMessages;
    private final StringBuilder streamBuf;
    private final StringBuilder inputBuffer;
    private boolean streaming;
    private boolean userHasSentMessage;

    // ── Streaming infrastructure ─────────────────────────────────────────
    private BlockingQueue<AgentEvent> agentQueue;
    private CompletableFuture<PermissionResponse> pendingPermission;
    private boolean permDialog;
    private String permToolName;
    private String permDesc;
    private int permCursor;
    private Program program;

    // ── Rewind dialog ───────────────────────────────────────────────────
    private boolean rewindDialog;
    private int rewindPhase;       // 0=snapshot list, 1=restore options
    private int rewindCursor;
    private int rewindOptionCursor;
    private java.util.List<com.mewcode.filehistory.FileHistory.Snapshot> rewindSnapshots;
    private com.mewcode.filehistory.FileHistory fileHistory;

    private static final String[] REWIND_OPTIONS = {
            "Restore code and conversation",
            "Restore conversation only",
            "Restore code only",
            "Never mind"
    };

    // ── AskUser dialog ──────────────────────────────────────────────────
    private final com.mewcode.tui.dialog.AskUserDialog askUserDialogState = new com.mewcode.tui.dialog.AskUserDialog();
    private CompletableFuture<Map<String, String>> askUserFuture;
    private AskUserTool askUserTool;

    // ── Advanced features ─────────────────────────────────────────────
    private volatile McpManager mcpManager;
    private volatile boolean interruptRequested;
    private final PermissionMode initialMode;
    private boolean planReady;
    private String planForApproval;
    private final Map<String, Integer> toolBlockIndexes = new java.util.HashMap<>();
    private SkillCatalog skillCatalog;
    private TaskList taskList;
    private MemoryManager memoryManager;
    private String instructionsContent = "";
    private String memoryContentField = "";

    // ── Slash menu ────────────────────────────────────────────────────
    private CommandRegistry cmdRegistry;
    private boolean slashMenuOpen;
    private List<com.mewcode.command.Command> slashMatches = new ArrayList<>();
    private int slashCursor;

    // ── Command history ─────────────────────────────────────────────────
    private final HistoryStore historyStore = new HistoryStore();
    private int historyIndex = -1;
    private String historyDraft = "";

    // ── @ file menu ──────────────────────────────────────────────────
    private boolean atMenuOpen;
    private List<String> atMatches = new ArrayList<>();

    private int atCursor;

    // ── Resume ──────────────────────────────────────────────────────────
    private List<com.mewcode.session.SessionManager.SessionInfo> resumeSessions = new ArrayList<>();
    private List<com.mewcode.session.SessionManager.SessionInfo> resumeFiltered = new ArrayList<>();
    private int resumeCursor;
    private String resumeSearch = "";

    // ── Session tracking ────────────────────────────────────────────────
    private String sessionId;

    // ── Plan mode ────────────────────────────────────────────────────
    private final PlanApprovalDialog planApprovalDialog = new PlanApprovalDialog();

    // ── Tool blocks (accumulated during a turn, archived on TurnComplete) ──
    private final List<ChatMessage.ToolBlockInfo> toolBlocks = new ArrayList<>();
    private ChatMessage.SubAgentBlockState activeSubAgent;

    // ── Sub-agent infrastructure ────────────────────────────────────────
    private SubAgentTaskManager subAgentTaskManager;
    private AgentTool agentToolRef;

    // ── Team infrastructure ────────────────────────────────────────────
    private final com.mewcode.teams.TeamManager teamManager = new com.mewcode.teams.TeamManager();
    private final ConcurrentLinkedQueue<SubAgentProgress> subAgentProgressQueue = new ConcurrentLinkedQueue<>();

    // ── MCP status ──────────────────────────────────────────────────────
    private volatile boolean mcpConnecting;
    private boolean pendingSingleProviderInit;
    private volatile String mcpInstructions = "";
    private volatile boolean mcpInstructionsOk;
    private volatile String mcpServerInfo = "";

    // ── Scroll tracking ─────────────────────────────────────────────────
    private int scrollOffset;
    private boolean userScrolled;

    // ── Spinner ─────────────────────────────────────────────────────────
    private static final String[] SPINNER_FRAMES = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};
    private int spinnerFrame = 0;

    private String thinkingVerb = "";
    private long thinkingStartMs;

    // ── Layout ──────────────────────────────────────────────────────────
    private int width;
    private int height;
    private final TerminalPortrait startupPortrait = TerminalPortrait.load();

    // ── Token counters ──────────────────────────────────────────────────
    private int totalInput;
    private int totalOutput;

    // ── Custom message for agent events ─────────────────────────────────
    public record AgentEventMessage() implements Message {}
    public record MailboxPollMessage() implements Message {}
    private record McpStatusMessage(List<String> errors) implements Message {}

    public MewCodeModel(List<ProviderConfig> providers, List<McpServerConfig> mcpServers,
                        List<HookConfig> hookConfigs, PermissionMode initialMode) {
        this.initialMode = initialMode;
        this.providers = providers != null ? providers : List.of();
        this.mcpServers = mcpServers != null ? mcpServers : List.of();
        this.hookConfigs = hookConfigs != null ? hookConfigs : List.of();
        if (this.providers.size() == 1) {
            this.selectedProvider = this.providers.get(0);
            this.state = AppState.CHAT;
            this.pendingSingleProviderInit = true;
        } else {
            this.state = AppState.PROVIDER_SELECT;
        }
        this.chatMessages = new ArrayList<>();
        this.streamBuf = new StringBuilder();
        this.inputBuffer = new StringBuilder();
        this.conversation = new ConversationManager();
        this.cmdRegistry = new CommandRegistry();
        this.historyStore.load();
        this.width = 80;
        this.height = 24;

        // Initialize hook engine
        this.hookEngine = new HookEngine();
        if (!this.hookConfigs.isEmpty()) {
            List<HookEngine.Hook> hooks = this.hookConfigs.stream().map(hc -> {
                HookEngine.EventName event = parseEventName(hc.getEvent());
                HookEngine.ActionType actionType = parseActionType(hc.getType());
                var action = new HookEngine.Action(actionType, hc.getCommand(), hc.getMessage());
                return new HookEngine.Hook(hc.getId(), event, hc.getCondition(), action, hc.isReject());
            }).toList();
            this.hookEngine.loadHooks(hooks);
        }
    }

    private static HookEngine.EventName parseEventName(String s) {
        if (s == null) return HookEngine.EventName.SESSION_START;
        return switch (s.toLowerCase()) {
            case "session_start" -> HookEngine.EventName.SESSION_START;
            case "session_end" -> HookEngine.EventName.SESSION_END;
            case "turn_start" -> HookEngine.EventName.TURN_START;
            case "turn_end" -> HookEngine.EventName.TURN_END;
            case "pre_send" -> HookEngine.EventName.PRE_SEND;
            case "post_receive" -> HookEngine.EventName.POST_RECEIVE;
            case "pre_tool_use" -> HookEngine.EventName.PRE_TOOL_USE;
            case "post_tool_use" -> HookEngine.EventName.POST_TOOL_USE;
            case "shutdown" -> HookEngine.EventName.SHUTDOWN;
            default -> HookEngine.EventName.SESSION_START;
        };
    }

    private static HookEngine.ActionType parseActionType(String s) {
        if (s == null) return HookEngine.ActionType.COMMAND;
        return switch (s.toLowerCase()) {
            case "command" -> HookEngine.ActionType.COMMAND;
            case "script" -> HookEngine.ActionType.SCRIPT;
            case "prompt" -> HookEngine.ActionType.PROMPT;
            default -> HookEngine.ActionType.COMMAND;
        };
    }

    /**
     * Stores a reference to the running Program so we can send messages from
     * background threads (e.g., the streaming poller).
     */
    public void setProgram(Program program) {
        this.program = program;
    }

    /**
     * Called from the SIGINT handler. If streaming, interrupts the response;
     * otherwise sends a QuitMessage to exit the application.
     */
    public void handleSigint() {
        if (program != null) program.send(new QuitMessage());
    }

    // ────────────────────────────────────────────────────────────────────
    // Model interface
    // ────────────────────────────────────────────────────────────────────

    public void shutdown() {
        com.mewcode.EventQueue.cancel(agentQueue);
        if (subAgentTaskManager != null) subAgentTaskManager.cancelAll();
        teamManager.closeAll();
        if (mcpManager != null) mcpManager.shutdown();
    }

    @Override
    public Command init() {
        return Command.checkWindowSize();
    }

    @Override
    public UpdateResult<? extends Model> update(Message msg) {
        if (pendingSingleProviderInit) {
            pendingSingleProviderInit = false;
            initializeProvider();
        }

        // ── Window resize ───────────────────────────────────────────────
        if (msg instanceof WindowSizeMessage wsm) {
            if (wsm.width() > 0) this.width = wsm.width();
            if (wsm.height() > 0) this.height = wsm.height();
            return UpdateResult.from(this);
        }

        // ── Ctrl+C / QuitMessage: interrupt streaming or quit ──────────
        if (msg instanceof QuitMessage) {
            if (streaming) {
                interruptResponse();
                return UpdateResult.from(this);
            }
        }
        if (msg instanceof KeyPressMessage kpm && kpm.key().equals("ctrl+c")) {
            if (streaming) {
                interruptResponse();
                return UpdateResult.from(this);
            }
            return UpdateResult.from(this, QuitMessage::new);
        }

        // ── Mouse events ────────────────────────────────────────────────
        if (msg instanceof com.williamcallahan.tui4j.compat.bubbletea.input.MouseMessage mm) {
            var btn = mm.getButton();
            if (btn == com.williamcallahan.tui4j.compat.bubbletea.input.MouseButton.MouseButtonWheelUp) {
                // scroll up — no viewport component, so this is a no-op for now
            } else if (btn == com.williamcallahan.tui4j.compat.bubbletea.input.MouseButton.MouseButtonWheelDown) {
                // scroll down
            }
            return UpdateResult.from(this);
        }

        if (msg instanceof McpStatusMessage mcp) {
            for (String error : mcp.errors()) chatMessages.add(new ChatMessage("error", "MCP: " + error));
            return UpdateResult.from(this);
        }

        // ── Agent streaming events ──────────────────────────────────────
        if (msg instanceof AgentEventMessage) {
            if (streaming) spinnerFrame++;
            return handleAgentEvents();
        }

        if (msg instanceof MailboxPollMessage) {
            if (streaming) {
                var poll = Command.tick(Duration.ofSeconds(2), t -> new MailboxPollMessage());
                return UpdateResult.from(this, poll);
            }
            var notes = new java.util.ArrayList<String>();
            if (state != AppState.CHAT || agent == null) {
                return UpdateResult.from(this, Command.tick(Duration.ofSeconds(2), t -> new MailboxPollMessage()));
            }
            notes.addAll(com.mewcode.teams.TeammateRunner.drainLeadMailbox(teamManager));
            if (subAgentTaskManager != null) {
                for (var n : subAgentTaskManager.drainNotifications()) {
                    notes.add("<task-notification>\n<task_id>" + n.taskId() + "</task_id>\n"
                            + "<status>" + n.status() + "</status>\n"
                            + "<result>" + n.output() + "</result>\n</task-notification>");
                }
            }
            if (notes.isEmpty()) {
                var poll = Command.tick(Duration.ofSeconds(2), t -> new MailboxPollMessage());
                return UpdateResult.from(this, poll);
            }
            for (String note : notes) {
                conversation.addSystemReminder(note);
            }
            streaming = true;
            thinkingStartMs = System.currentTimeMillis();
            thinkingVerb = SpinnerVerbs.random();
            streamBuf.setLength(0);
            toolBlocks.clear();
            toolBlockIndexes.clear();
            agentQueue = agent.run(conversation);
            var pollCmd = Command.tick(POLL_INTERVAL, t -> new AgentEventMessage());
            return UpdateResult.from(this, pollCmd);
        }

        // ── Permission dialog ────────────────────────────────────────────
        if (msg instanceof KeyPressMessage kpm && permDialog) {
            return handlePermDialogKey(kpm);
        }

        // ── Rewind dialog ────────────────────────────────────────────────
        if (msg instanceof KeyPressMessage kpm && rewindDialog) {
            return handleRewindKey(kpm);
        }

        // ── Plan approval dialog ────────────────────────────────────────
        if (msg instanceof KeyPressMessage kpm && planApprovalDialog.isActive()) {
            return handlePlanApprovalKey(kpm);
        }

        // ── AskUser dialog ──────────────────────────────────────────────
        if (msg instanceof KeyPressMessage kpm && askUserDialogState.isActive()) {
            return handleAskUserDialogKey(kpm);
        }

        // ── Dispatch to state-specific handler ──────────────────────────
        if (msg instanceof KeyPressMessage kpm) {
            return switch (state) {
                case PROVIDER_SELECT -> handleProviderSelectKey(kpm);
                case CHAT -> handleChatKey(kpm);
                case RESUME -> handleResumeKey(kpm);
            };
        }

        return UpdateResult.from(this);
    }

    @Override
    public String view() {
        return switch (state) {
            case PROVIDER_SELECT -> viewProviderSelect();
            case CHAT -> viewChat();
            case RESUME -> viewResume();
        };
    }

    // ────────────────────────────────────────────────────────────────────
    // Provider selection
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handleProviderSelectKey(KeyPressMessage kpm) {
        String key = kpm.key();
        return switch (key) {
            case "up", "k" -> {
                if (providerCursor > 0) providerCursor--;
                yield UpdateResult.from(this);
            }
            case "down", "j" -> {
                if (providerCursor < providers.size() - 1) providerCursor++;
                yield UpdateResult.from(this);
            }
            case "enter" -> {
                if (providers.isEmpty()) yield UpdateResult.from(this);
                selectedProvider = providers.get(providerCursor);
                initializeProvider();
                state = AppState.CHAT;
                yield UpdateResult.from(this);
            }
            default -> UpdateResult.from(this);
        };
    }

    private void initializeProvider() {
        try {
            String workDir = System.getProperty("user.dir");

            memoryManager = new MemoryManager(workDir);

            var env = PromptBuilder.detectEnvironment(selectedProvider.getModel());
            instructionsContent = MemoryManager.loadInstructions(workDir);
            memoryContentField = buildMemorySection();
            var options = new PromptBuilder.BuildOptions(null);
            String systemPrompt = PromptBuilder.buildSystemPrompt(env, options);

            client = LlmClient.create(selectedProvider, systemPrompt);
            String protocol = selectedProvider.getProtocol();

            registry = ToolRegistry.createDefault();

            registry.register(new ToolSearchTool(registry, protocol));
            var exitPlanTool = new com.mewcode.tool.impl.ExitPlanModeTool();
            exitPlanTool.setIsPlanMode(() -> permChecker != null && permChecker.getMode() == PermissionMode.PLAN);
            exitPlanTool.setPlanExists(() -> com.mewcode.plan.PlanFile.planExists());
            registry.register(exitPlanTool);
            askUserTool = new AskUserTool();
            registry.register(askUserTool);
            agentToolRef = new AgentTool(client, registry, protocol, selectedProvider);
            subAgentTaskManager = new SubAgentTaskManager();
            agentToolRef.setProgressListener(this::handleSubAgentProgress);
            agentToolRef.setTaskManager(subAgentTaskManager);
            agentToolRef.setAgentSpecs(com.mewcode.subagent.AgentLoader.loadAll(Path.of(workDir)));
            agentToolRef.setModelResolver(model -> providers.stream()
                    .filter(p -> protocol.equals(p.getProtocol())
                            && (model.equals(p.getName()) || model.equals(p.getModel())))
                    .findFirst().map(p -> LlmClient.create(p, systemPrompt)).orElse(null));
            sessionId = SessionManager.newId();
            registry.register(agentToolRef);

            // Worktree tools and integration
            var worktreeManager = new com.mewcode.worktree.WorktreeManager(
                    workDir, java.util.List.of(), 720);
            agentToolRef.setWorktreeManager(worktreeManager);
            registry.register(new com.mewcode.tool.impl.EnterWorktreeTool(worktreeManager, sessionId));
            registry.register(new com.mewcode.tool.impl.ExitWorktreeTool(worktreeManager));
            // Restore session from previous crash
            var savedSession = com.mewcode.worktree.WorktreeSessionStore.load(workDir);
            if (savedSession != null && java.nio.file.Files.isDirectory(java.nio.file.Path.of(savedSession.worktreePath()))) {
                com.mewcode.worktree.WorktreeSessionStore.restoreSession(savedSession);
            }

            taskList = new TaskList("default", workDir);
            registry.register(new TaskTools.TaskCreateTool(taskList));
            registry.register(new TaskTools.TaskGetTool(taskList));
            registry.register(new TaskTools.TaskListTool(taskList));
            registry.register(new TaskTools.TaskUpdateTool(taskList));

            // Team tools (ch15)
            agentToolRef.setTeamManager(teamManager);
            registry.register(new com.mewcode.teams.TeamTools.TeamCreateTool(teamManager));
            registry.register(new com.mewcode.teams.TeamTools.TeamDeleteTool(teamManager));
            registry.register(new com.mewcode.teams.TeamTools.SendMessageTool(teamManager, "lead"));

            permChecker = new PermissionChecker(
                    initialMode, Path.of(workDir));

            agent = new Agent(client, registry, protocol, selectedProvider);
            bindFileHistory(workDir, sessionId);
            agent.setInstructions(instructionsContent);
            agent.setMemoryContent(memoryContentField);
            agent.setChecker(permChecker);
            agentToolRef.setExecutionContext(permChecker::getMode, agent::effectiveWorkDir);
            agent.setWorkDir(workDir);
            agent.setSessionId(sessionId);

            // Team notification drain: team mailbox + sub-agent task notifications
            final var teamMgrCapture = teamManager;
            agent.setNotificationFn(() -> {
                var notes = new java.util.ArrayList<String>();
                // Drain team mailbox (ch15)
                notes.addAll(com.mewcode.teams.TeammateRunner.drainLeadMailbox(teamMgrCapture));
                // Drain background task notifications (ch13)
                if (subAgentTaskManager != null) {
                    for (var n : subAgentTaskManager.drainNotifications()) {
                        notes.add("<task-notification>Task %s: %s (%s)\\n%s</task-notification>"
                                .formatted(n.taskId(), n.name(), n.status(), n.output()));
                    }
                }
                return notes;
            });

            setSkillToolFilter(null);

            if (!mcpServers.isEmpty()) {
                mcpConnecting = true;
                final var registryRef = registry;
                Thread.ofVirtual().name("mcp-connect").start(() -> {
                    try {
                        mcpManager = new McpManager(mcpServers);
                        var result = mcpManager.connectAll();
                        for (var t : result.tools()) registryRef.register(t);
                        mcpServerInfo = "Connected to %d MCP server(s), %d tools registered".formatted(
                            result.servers().size(), result.tools().size());
                        if (program != null) program.send(new McpStatusMessage(result.errors()));
                        var mcpParts = new ArrayList<String>();
                        for (var s : result.servers()) {
                            var sb2 = new StringBuilder();
                            sb2.append("## ").append(s.name()).append("\n");
                            if (s.instructions() != null && !s.instructions().isBlank()) {
                                sb2.append(s.instructions()).append("\n");
                            }
                            var toolNames = registryRef.listTools().stream()
                                    .filter(t -> t.name().startsWith("mcp__" + McpManager.sanitizeName(s.name()) + "__"))
                                    .map(com.mewcode.tool.Tool::name)
                                    .toList();
                            if (!toolNames.isEmpty()) {
                                sb2.append("\nAvailable tools: ").append(String.join(", ", toolNames));
                            }
                            mcpParts.add(sb2.toString());
                        }
                        if (!mcpParts.isEmpty()) {
                            mcpInstructions = "# MCP Server Instructions\n\n"
                                    + "The following MCP servers are connected. Use their tools when the user asks.\n\n"
                                    + String.join("\n\n", mcpParts);
                        }
                    } catch (Exception e) {
                        if (program != null) program.send(new McpStatusMessage(List.of(e.getMessage())));
                    } finally {
                        mcpConnecting = false;
                    }
                });
            }

            skillCatalog = SkillCatalog.loadCatalog(workDir);

            wireSkillsToAgent();

            agent.setHookEngine(hookEngine);
            fireHook(HookEngine.EventName.SESSION_START, null, null);

        } catch (Exception e) {
            chatMessages.add(new ChatMessage("error",
                    "Failed to initialize: " + e.getMessage()));
        }
    }

    private void bindFileHistory(String workDir, String id) {
        fileHistory = new com.mewcode.filehistory.FileHistory(workDir, id);
        var cache = new com.mewcode.tool.FileStateCache();
        for (var tool : registry.listTools()) {
            if (tool instanceof com.mewcode.tool.impl.EditFileTool edit) {
                edit.setFileHistory(fileHistory);
                edit.setFileStateCache(cache);
            } else if (tool instanceof com.mewcode.tool.impl.WriteFileTool write) {
                write.setFileHistory(fileHistory);
                write.setFileStateCache(cache);
            } else if (tool instanceof com.mewcode.tool.impl.ReadFileTool read) {
                read.setFileStateCache(cache);
            }
        }
        agent.setFileHistory(fileHistory);
    }

    private void setSkillToolFilter(java.util.function.Predicate<String> skillFilter) {
        agent.setToolNameFilter(name -> (skillFilter == null || skillFilter.test(name))
                && (teamManager.listTeams().isEmpty()
                    || com.mewcode.teams.Coordinator.isCoordinatorTool(name)));
    }

    private void wireSkillsToAgent() {
        if (skillCatalog == null || cmdRegistry == null) return;
        for (var meta : skillCatalog.list()) {
            registerSkillCommand(meta.name());
        }
    }

    private void registerSkillCommand(String name) {
        if (cmdRegistry.find(name).isPresent()) return;
        var skill = skillCatalog.get(name);
        if (skill.isEmpty()) return;

        var meta = skill.get().meta();
        var cmd = new com.mewcode.command.Command(name, meta.description() + " [skill]",
                              new String[]{}, com.mewcode.command.Command.CommandType.PROMPT, false);

        String captured = name;
        cmdRegistry.register(cmd, ctx -> {
            var selected = skillCatalog.getFull(captured).orElseThrow();
            var host = new com.mewcode.skill.SkillForkHost() {
                @Override public void activateSkill(String name, String body) {}
                @Override public void setToolFilter(java.util.function.Predicate<String> filter) {
                    setSkillToolFilter(filter);
                }
                @Override public ToolRegistry toolRegistry() { return registry; }
                @Override public void recordSkillInvocation(String name, String body) {
                    agent.getRecoveryState().recordSkillInvocation(name, body);
                }
                @Override public List<com.mewcode.conversation.Message> snapshotParentMessages() {
                    return conversation.getMessages();
                }
                @Override public String runSubAgent(String body, List<com.mewcode.conversation.Message> seed,
                                                    List<String> allowed, String model) {
                    return agentToolRef.launchSkill(captured, body, seed, allowed, model);
                }
            };
            return "fork".equals(selected.meta().mode())
                    ? com.mewcode.skill.SkillExecutor.executeFork(selected, ctx.args(), host)
                    : com.mewcode.skill.SkillExecutor.executeInline(selected, ctx.args(), host);
        });
    }

    private String renderBanner() {
        String provider = selectedProvider == null ? "Select a provider"
                : selectedProvider.getName() + " / " + selectedProvider.getModel();
        String workDir = agent == null ? System.getProperty("user.dir") : agent.effectiveWorkDir().toString();
        String title = Styles.banner.render(MewCode.NAME) + "  " + Styles.bannerDim.render("v" + MewCode.VERSION);
        int surroundingRows = state == AppState.PROVIDER_SELECT ? providers.size() + 7 : 6;
        var portrait = startupPortrait.fit(width - 30, height - surroundingRows);
        int textWidth = width - portrait.width() - 4;
        var rows = System.getenv("NO_COLOR") == null ? portrait.color() : portrait.monochrome();

        if (width < 62 || rows.size() < 6 || state == AppState.RESUME) {
            return "  " + title + "\n  " + Styles.bannerDim.render(fitBannerText(provider, width - 3));
        }
        var header = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) header.append('\n');
            header.append(' ').append(rows.get(i)).append("   ");
            switch (i) {
                case 2 -> header.append(title);
                case 4 -> header.append(Styles.normalItem.render(fitBannerText(provider, textWidth)));
                case 5 -> header.append(Styles.bannerDim.render(fitBannerText(workDir, textWidth)));
                default -> {}
            }
        }
        return header.toString();
    }

    private static String fitBannerText(String text, int columns) {
        String clean = text.replaceAll("\\p{Cntrl}", "");
        if (columns <= 0) return "";
        int used = 0;
        var result = new StringBuilder();
        for (int offset = 0; offset < clean.length();) {
            int cp = clean.codePointAt(offset);
            int cells = cp < 0x1100 ? 1 : 2;
            if (used + cells > columns - 1) return result + "…";
            result.appendCodePoint(cp);
            used += cells;
            offset += Character.charCount(cp);
        }
        return result.toString();
    }

    private String viewProviderSelect() {
        var sb = new StringBuilder();
        sb.append("\n");
        sb.append(renderBanner());
        sb.append("\n\n");
        sb.append(Styles.selectLabel.render("  Select a Provider"));
        sb.append("\n\n");

        for (int i = 0; i < providers.size(); i++) {
            var p = providers.get(i);
            String label = p.getName() + " (" + p.getModel() + ")";
            if (i == providerCursor) {
                sb.append(Styles.selectedItem.render("  ❯ " + label));
            } else {
                sb.append(Styles.normalItem.render("    " + label));
            }
            sb.append("\n");
        }

        sb.append("\n");
        sb.append(Styles.statusBar.render("  j/k to move · enter to select · ctrl+c to quit"));
        sb.append("\n");
        return sb.toString();
    }

    // ────────────────────────────────────────────────────────────────────
    // Chat
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handleChatKey(KeyPressMessage kpm) {
        String key = kpm.key();

        // shift+tab: cycle permission mode
        if (key.equals("shift+tab") && !streaming && permChecker != null) {
            var current = permChecker.getMode();
            var next = switch (current) {
                case DEFAULT -> PermissionMode.ACCEPT_EDITS;
                case ACCEPT_EDITS -> PermissionMode.PLAN;
                case PLAN -> PermissionMode.BYPASS;
                case BYPASS -> PermissionMode.DEFAULT;
            };
            permChecker.setMode(next);
            // Status bar already shows the mode — no need for a chat message
            return UpdateResult.from(this);
        }

        // ctrl+o: toggle tool block fold/unfold
        if (key.equals("ctrl+o")) {
            for (var msg : chatMessages) {
                if ("tool_group".equals(msg.role) || "tool_collapsed".equals(msg.role)
                        || "sub_agent".equals(msg.role)) {
                    msg.expanded = !msg.expanded;
                }
            }
            return UpdateResult.from(this);
        }

        // ctrl+j: insert newline without sending
        if (key.equals("ctrl+j")) {
            inputBuffer.append('\n');
            return UpdateResult.from(this);
        }

        if (streaming && key.equals("escape")) {
            interruptResponse();
            return UpdateResult.from(this);
        }
        if (streaming && key.equals("enter")) {
            if (!inputBuffer.isEmpty() && !interruptRequested) {
                interruptResponse();
                chatMessages.add(new ChatMessage("system", "Stopping the current turn. Your draft is ready to send."));
            }
            return UpdateResult.from(this);
        }

        // pgup/pgdown/home/end: viewport scrolling
        if (key.equals("pgup")) {
            scrollOffset = Math.min(scrollOffset + Math.max(height - 6, 1), chatMessages.size());
            userScrolled = true;
            return UpdateResult.from(this);
        }
        if (key.equals("pgdown")) {
            scrollOffset = Math.max(scrollOffset - Math.max(height - 6, 1), 0);
            userScrolled = scrollOffset > 0;
            return UpdateResult.from(this);
        }
        if (key.equals("home")) {
            scrollOffset = Math.max(chatMessages.size() - 1, 0);
            userScrolled = true;
            return UpdateResult.from(this);
        }
        if (key.equals("end")) {
            scrollOffset = 0;
            userScrolled = false;
            return UpdateResult.from(this);
        }

        // Slash menu open: handle navigation
        if (slashMenuOpen) {
            return switch (key) {
                case "up" -> {
                    if (slashCursor > 0) slashCursor--;
                    yield UpdateResult.from(this);
                }
                case "down" -> {
                    if (slashCursor < slashMatches.size() - 1) slashCursor++;
                    yield UpdateResult.from(this);
                }
                case "enter", "tab" -> {
                    if (streaming) yield UpdateResult.from(this);
                    if (!slashMatches.isEmpty()) {
                        var cmd = slashMatches.get(slashCursor);
                        inputBuffer.setLength(0);
                        slashMenuOpen = false;
                        yield executeSlashCommand(cmd, "");
                    }
                    yield UpdateResult.from(this);
                }
                case "escape" -> {
                    slashMenuOpen = false;
                    yield UpdateResult.from(this);
                }
                default -> {
                    if (key.equals("backspace") || key.equals("ctrl+h")) {
                        if (!inputBuffer.isEmpty()) inputBuffer.deleteCharAt(inputBuffer.length() - 1);
                        updateSlashMenu();
                    } else {
                        char[] runes = kpm.runes();
                        if (runes != null && runes.length > 0) {
                            for (char ch : runes) if (ch >= 32) inputBuffer.append(ch);
                        } else if (key.length() == 1 && key.charAt(0) >= 32) {
                            inputBuffer.append(key.charAt(0));
                        }
                        updateSlashMenu();
                    }
                    yield UpdateResult.from(this);
                }
            };
        }

        // @ file menu open: handle navigation
        if (atMenuOpen) {
            return switch (key) {
                case "up" -> { if (atCursor > 0) atCursor--; yield UpdateResult.from(this); }
                case "down" -> { if (atCursor < atMatches.size() - 1) atCursor++; yield UpdateResult.from(this); }
                case "enter", "tab" -> {
                    if (!atMatches.isEmpty()) {
                        String selected = atMatches.get(atCursor);
                        int atIdx = inputBuffer.lastIndexOf("@");
                        if (atIdx >= 0) inputBuffer.replace(atIdx, inputBuffer.length(), "@" + selected + " ");
                    }
                    atMenuOpen = false;
                    yield UpdateResult.from(this);
                }
                case "escape" -> { atMenuOpen = false; yield UpdateResult.from(this); }
                default -> {
                    if (key.equals("backspace") || key.equals("ctrl+h")) {
                        if (!inputBuffer.isEmpty()) inputBuffer.deleteCharAt(inputBuffer.length() - 1);
                        updateAtMenu();
                    } else {
                        char[] runes = kpm.runes();
                        if (runes != null && runes.length > 0) {
                            for (char ch : runes) if (ch >= 32) inputBuffer.append(ch);
                        } else if (key.length() == 1 && key.charAt(0) >= 32) {
                            inputBuffer.append(key.charAt(0));
                        }
                        updateAtMenu();
                    }
                    yield UpdateResult.from(this);
                }
            };
        }

        // Enter sends a message or slash command
        if (key.equals("enter")) {
            if (inputBuffer.isEmpty()) return UpdateResult.from(this);
            String text = inputBuffer.toString().trim();
            if (text.startsWith("/")) {
                String[] parts = text.substring(1).split("\\s+", 2);
                String cmdName = parts[0];
                String cmdArgs = parts.length > 1 ? parts[1] : "";
                var cmd = cmdRegistry.find(cmdName);
                if (cmd.isPresent()) {
                    inputBuffer.setLength(0);
                    return executeSlashCommand(cmd.get(), cmdArgs);
                } else {
                    inputBuffer.setLength(0);
                    chatMessages.add(new ChatMessage("error",
                            "Unknown command: /" + cmdName + " — type /help to see available commands"));
                    return UpdateResult.from(this);
                }
            }
            return sendUserMessage();
        }

        // History navigation (up/down when not streaming)
        if (!streaming && (key.equals("up") || key.equals("down"))) {
            var entries = historyStore.getEntries();
            if (!entries.isEmpty()) {
                if (key.equals("up")) {
                    if (historyIndex < 0) {
                        historyDraft = inputBuffer.toString();
                        historyIndex = entries.size() - 1;
                    } else if (historyIndex > 0) {
                        historyIndex--;
                    }
                    inputBuffer.setLength(0);
                    inputBuffer.append(entries.get(historyIndex));
                } else {
                    if (historyIndex >= 0) {
                        historyIndex++;
                        if (historyIndex >= entries.size()) {
                            historyIndex = -1;
                            inputBuffer.setLength(0);
                            inputBuffer.append(historyDraft);
                        } else {
                            inputBuffer.setLength(0);
                            inputBuffer.append(entries.get(historyIndex));
                        }
                    }
                }
            }
            return UpdateResult.from(this);
        }

        // Backspace (DEL 0x7F on Linux/macOS, BS 0x08 aka ctrl+h on Windows)
        if (key.equals("backspace") || key.equals("ctrl+h")) {
            if (!inputBuffer.isEmpty()) {
                inputBuffer.deleteCharAt(inputBuffer.length() - 1);
                updateSlashMenu();
            }
            return UpdateResult.from(this);
        }

        // Space
        if (key.equals("space") || key.equals(" ")) {
            inputBuffer.append(' ');
            return UpdateResult.from(this);
        }

        // Tab
        if (key.equals("tab")) {
            inputBuffer.append("    ");
            return UpdateResult.from(this);
        }

        // Regular character input — use runes() for Unicode support (Chinese, etc.)
        char[] runes = kpm.runes();
        if (runes != null && runes.length > 0) {
            for (char ch : runes) {
                if (ch >= 32) {
                    inputBuffer.append(ch);
                }
            }
            if (inputBuffer.length() == 1 && inputBuffer.charAt(0) == '/') {
                updateSlashMenu();
            } else if (slashMenuOpen) {
                updateSlashMenu();
            }
            // Check for @ trigger
            String text = inputBuffer.toString();
            int atIdx = text.lastIndexOf('@');
            if (atIdx >= 0 && !text.substring(atIdx).contains(" ")) {
                updateAtMenu();
            }
            return UpdateResult.from(this);
        }

        // Fallback: single printable key string (ASCII)
        if (key.length() == 1 && key.charAt(0) >= 32) {
            inputBuffer.append(key.charAt(0));
            if (key.charAt(0) == '/' && inputBuffer.length() == 1) {
                updateSlashMenu();
            } else if (slashMenuOpen) {
                updateSlashMenu();
            }
            if (key.charAt(0) == '@') updateAtMenu();
            return UpdateResult.from(this);
        }

        return UpdateResult.from(this);
    }

    private void updateSlashMenu() {
        String text = inputBuffer.toString();
        if (text.startsWith("/") && !text.contains(" ")) {
            String prefix = text.substring(1);
            slashMatches = cmdRegistry.search(prefix);
            slashMenuOpen = !slashMatches.isEmpty();
            slashCursor = 0;
        } else {
            slashMenuOpen = false;
        }
    }

    private void updateAtMenu() {
        String text = inputBuffer.toString();
        int atIdx = text.lastIndexOf('@');
        if (atIdx < 0) { atMenuOpen = false; return; }
        String prefix = text.substring(atIdx + 1);
        if (prefix.contains(" ")) { atMenuOpen = false; return; }

        var skipDirs = Set.of(".git", "node_modules", ".venv", "__pycache__", ".mewcode", "build", ".gradle");
        var matches = new ArrayList<String>();
        try {
            var dir = Path.of(System.getProperty("user.dir"));
            try (var stream = java.nio.file.Files.list(dir)) {
                stream.filter(p -> {
                    String name = p.getFileName().toString();
                    if (name.startsWith(".") && prefix.isEmpty()) return false;
                    if (skipDirs.contains(name)) return false;
                    return prefix.isEmpty() || name.toLowerCase().startsWith(prefix.toLowerCase());
                }).sorted().limit(10).forEach(p -> matches.add(p.getFileName().toString()));
            }
        } catch (Exception ignored) {}

        atMatches = matches;
        atMenuOpen = !matches.isEmpty();
        atCursor = 0;
    }

    private static final Set<String> AT_SKIP_DIRS = Set.of(
            ".git", "node_modules", ".venv", "__pycache__", ".mewcode", "build", ".gradle");

    private UpdateResult<MewCodeModel> executeSlashCommand(com.mewcode.command.Command cmd, String args) {
        return switch (cmd.type()) {
            case LOCAL -> {
                var ctx = buildCommandContext(args);
                String output = cmdRegistry.execute(cmd.name(), ctx);
                if (output != null && !output.isEmpty()) {
                    chatMessages.add(new ChatMessage("system", output));
                }
                yield UpdateResult.from(this);
            }
            case LOCAL_UI -> {
                switch (cmd.name()) {
                    case "clear" -> startFreshSession();
                    case "session" -> manageSession(args);
                    case "permission" -> managePermission(args);
                    case "tasks" -> manageTasks(args);
                    case "model" -> chatMessages.add(new ChatMessage("system", selectedProvider == null
                            ? "No provider selected."
                            : "%s / %s (%s)".formatted(selectedProvider.getName(), selectedProvider.getModel(),
                                    selectedProvider.getProtocol())));
                    case "compact" -> {
                        if (agent != null) {
                            try {
                                var schemas = agent.getRegistry() != null
                                        ? agent.getRegistry().getAllSchemas(agent.getProtocol())
                                        : java.util.List.<java.util.Map<String, Object>>of();
                                String msg = com.mewcode.compact.ContextCompactor.forceCompact(
                                        conversation, client, selectedProvider.resolvedContextWindow(),
                                        System.getProperty("user.dir"), sessionId,
                                        agent.getRecoveryState(), schemas);
                                chatMessages.add(new ChatMessage("system", "⟳ " + msg));
                            } catch (Exception e) {
                                chatMessages.add(new ChatMessage("error", "Compact failed: " + e.getMessage()));
                            }
                        }
                    }
                    case "plan" -> {
                        if (permChecker != null) {
                            permChecker.setMode(PermissionMode.PLAN);
                            String planPath = PlanFile.getOrCreatePlanPath(agent.effectiveWorkDir().toString());
                            chatMessages.add(new ChatMessage("system",
                                    "Entered Plan mode. Plan file: %s\nExplore the codebase and design your approach."
                                            .formatted(planPath)));
                        }
                    }
                    case "resume" -> {
                        resumeSessions = SessionManager.listSessions(System.getProperty("user.dir"));
                        resumeFiltered = new ArrayList<>(resumeSessions);
                        resumeCursor = 0;
                        resumeSearch = "";
                        state = AppState.RESUME;
                    }
                    case "rewind" -> {
                        if (fileHistory == null || !fileHistory.hasSnapshots()) {
                            chatMessages.add(new ChatMessage("system", "No checkpoints to rewind to."));
                        } else {
                            rewindSnapshots = fileHistory.getSnapshots();
                            rewindCursor = rewindSnapshots.size() - 1;
                            rewindPhase = 0;
                            rewindOptionCursor = 0;
                            rewindDialog = true;
                        }
                    }
                }
                yield UpdateResult.from(this);
            }
            case PROMPT -> {
                boolean isSkill = cmd.description() != null && cmd.description().endsWith("[skill]");
                String prompt;
                try {
                    prompt = cmdRegistry.execute(cmd.name(), buildCommandContext(args));
                } catch (IllegalStateException e) {
                    chatMessages.add(new ChatMessage("error", e.getMessage()));
                    yield UpdateResult.from(this);
                }

                String displayText = "/" + cmd.name();
                if (args != null && !args.isEmpty()) displayText += " " + args;
                chatMessages.add(new ChatMessage("user", displayText));
                SessionManager.saveMessage(System.getProperty("user.dir"), sessionId, "user", displayText);
                userHasSentMessage = true;

                if (prompt != null && !prompt.isBlank()) {
                    conversation.addUserMessage(prompt);
                }
                if (!isSkill && args != null && !args.isEmpty()) {
                    conversation.addUserMessage(args);
                }

                streaming = true;
                streamBuf.setLength(0);
                thinkingVerb = SpinnerVerbs.random();
                thinkingStartMs = System.currentTimeMillis();

                fireHook(HookEngine.EventName.TURN_START, null, null);

                try {
                    agentQueue = agent.run(conversation);
                } catch (Exception e) {
                    streaming = false;
                    chatMessages.add(new ChatMessage("error", "Agent error: " + e.getMessage()));
                    yield UpdateResult.from(this);
                }

                var pollCmd = Command.tick(POLL_INTERVAL, t -> new AgentEventMessage());
                if (isSkill) {
                    String loadedLine = Styles.system.render(
                        "  skill(" + cmd.name() + ")\n  Successfully loaded skill");
                    yield UpdateResult.from(this, Command.batch(Command.println(loadedLine), pollCmd));
                }
                yield UpdateResult.from(this, pollCmd);
            }
        };
    }

    private void startFreshSession() {
        chatMessages.clear();
        conversation = new ConversationManager();
        sessionId = SessionManager.newId();
        totalInput = 0;
        totalOutput = 0;
        if (agent != null) {
            agent.setSessionId(sessionId);
            bindFileHistory(System.getProperty("user.dir"), sessionId);
        }
        mcpInstructionsOk = false;
    }

    private void manageSession(String args) {
        String action = args.strip().toLowerCase(java.util.Locale.ROOT);
        switch (action) {
            case "", "info" -> chatMessages.add(new ChatMessage("system", "Session " + sessionId
                    + " · " + conversation.size() + " context messages"));
            case "list" -> {
                var sessions = SessionManager.listSessions(System.getProperty("user.dir"));
                if (sessions.isEmpty()) {
                    chatMessages.add(new ChatMessage("system", "No saved sessions."));
                } else {
                    var overview = new StringBuilder("Recent sessions\n");
                    for (var session : sessions.stream().limit(15).toList()) {
                        overview.append("  ").append(session.id()).append(" · ")
                                .append(session.messageCount()).append(" records · ")
                                .append(SessionManager.formatRelativeTime(session.modTime())).append('\n');
                    }
                    overview.append("Use /resume to open a session.");
                    chatMessages.add(new ChatMessage("system", overview.toString()));
                }
            }
            case "new" -> startFreshSession();
            default -> chatMessages.add(new ChatMessage("system", "Usage: /session [info|list|new]"));
        }
    }

    private void managePermission(String args) {
        if (permChecker == null) {
            chatMessages.add(new ChatMessage("error", "Permission checker is unavailable."));
            return;
        }
        String[] parts = args.strip().split("\\s+", 2);
        if (parts[0].isEmpty() || "info".equalsIgnoreCase(parts[0])) {
            chatMessages.add(new ChatMessage("system", "Permission mode: " + permChecker.getMode()));
            return;
        }
        if (parts.length == 2 && "mode".equalsIgnoreCase(parts[0])) {
            try {
                PermissionMode mode = PermissionMode.fromConfig(parts[1]);
                permChecker.setMode(mode);
                chatMessages.add(new ChatMessage("system", "Permission mode: " + mode));
                return;
            } catch (IllegalArgumentException ignored) {
                // Show accepted modes below.
            }
        }
        chatMessages.add(new ChatMessage("system", "Usage: /permission [info|mode <default|accept_edits|plan|bypass>]"));
    }

    private void manageTasks(String args) {
        if (subAgentTaskManager == null) {
            chatMessages.add(new ChatMessage("system", "Background agents are unavailable."));
            return;
        }
        String[] parts = args.strip().split("\\s+", 2);
        if (parts[0].isEmpty() || "list".equalsIgnoreCase(parts[0])) {
            var tasks = subAgentTaskManager.listTasks();
            String listing = tasks.stream().map(t -> "  " + t.id() + " · " + t.status() + " · " + t.name())
                    .collect(java.util.stream.Collectors.joining("\n"));
            chatMessages.add(new ChatMessage("system", listing.isEmpty()
                    ? "No background tasks." : "Background tasks\n" + listing));
        } else if (parts.length == 2 && "cancel".equalsIgnoreCase(parts[0])) {
            boolean stopped = subAgentTaskManager.cancelTask(parts[1]);
            chatMessages.add(new ChatMessage("system", stopped
                    ? "Cancellation requested for " + parts[1] : "No running task with ID " + parts[1]));
        } else {
            chatMessages.add(new ChatMessage("system", "Usage: /tasks [list|cancel ID]"));
        }
    }

    private com.mewcode.command.CommandContext buildCommandContext(String args) {
        String workDir = System.getProperty("user.dir");
        String model = selectedProvider != null ? selectedProvider.getModel() : "unknown";
        return new com.mewcode.command.CommandContext(
                args,
                workDir,
                model,
                () -> permChecker != null ? permChecker.getMode().name().toLowerCase() : "default",
                () -> registry != null ? registry.listTools().size() : 0,
                () -> new int[]{totalInput, totalOutput},
                () -> memoryManager != null ? memoryManager.getMemories() : java.util.List.of(),
                () -> { if (memoryManager != null) memoryManager.clear(); },
                () -> sessionId != null ? "Session: " + sessionId : "No active session",
                () -> skillCatalog != null
                        ? skillCatalog.list().stream().map(s -> s.name()).toList()
                        : java.util.List.of(),
                () -> mcpServerInfo
        );
    }

    private UpdateResult<MewCodeModel> sendUserMessage() {
        String userText = inputBuffer.toString().trim();
        inputBuffer.setLength(0);
        userScrolled = false;
        scrollOffset = 0;

        if (userText.isEmpty()) return UpdateResult.from(this);
        if (agent == null) {
            chatMessages.add(new ChatMessage("error", "No agent configured."));
            return UpdateResult.from(this);
        }

        if (conversation.getMessages().isEmpty() && memoryManager != null) {
            memoryManager.injectMemories(conversation);
        }

        chatMessages.add(new ChatMessage("user", userText));
        userHasSentMessage = true;
        conversation.addUserMessage(userText);
        SessionManager.saveMessage(System.getProperty("user.dir"), sessionId, "user", userText);
        historyStore.append(userText);
        historyIndex = -1;

        if (!mcpInstructions.isEmpty() && !mcpInstructionsOk) {
            conversation.addSystemReminder(mcpInstructions);
            mcpInstructionsOk = true;
        }

        // Start memory recall prefetch — runs in a virtual thread with 8s timeout.
        var prefetchFuture = prefetchRelevantMemories(userText);

        streaming = true;
        streamBuf.setLength(0);
        thinkingVerb = SpinnerVerbs.random();
        thinkingStartMs = System.currentTimeMillis();

        fireHook(HookEngine.EventName.TURN_START, null, null);

        // Collect prefetched recall with 3s timeout, inject as system-reminder.
        collectPrefetchedRecall(conversation, prefetchFuture);

        try {
            agentQueue = agent.run(conversation);
        } catch (Exception e) {
            streaming = false;
            chatMessages.add(new ChatMessage("error", "Agent error: " + e.getMessage()));
            return UpdateResult.from(this);
        }

        Command pollCmd = Command.tick(POLL_INTERVAL, t -> new AgentEventMessage());
        return UpdateResult.from(this, pollCmd);
    }

    // ────────────────────────────────────────────────────────────────────
    // Streaming event processing
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handleAgentEvents() {
        drainSubAgentProgress();

        if (agentQueue == null) return UpdateResult.from(this);

        var events = new ArrayList<AgentEvent>();
        agentQueue.drainTo(events);

        boolean loopDone = false;

        for (var event : events) {
            switch (event) {
                case AgentEvent.StreamText e -> streamBuf.append(e.text());
                case AgentEvent.ThinkingText e -> {}
                case AgentEvent.ThinkingComplete e -> {}
                case AgentEvent.ToolUseEvent e -> {
                    var block = new ChatMessage.ToolBlockInfo(
                            e.toolName(), e.args(), null, false, 0, false, true);
                    Integer index = toolBlockIndexes.putIfAbsent(e.toolId(), toolBlocks.size());
                    if (index == null) toolBlocks.add(block);
                    else toolBlocks.set(index, block);
                }
                case AgentEvent.ToolResultEvent e -> {
                    Integer index = toolBlockIndexes.get(e.toolId());
                    if (index != null) {
                        var block = toolBlocks.get(index);
                        toolBlocks.set(index, new ChatMessage.ToolBlockInfo(e.toolName(), block.args(), e.output(),
                                e.isError(), e.elapsed(), true, false));
                    }
                    if ("ExitPlanMode".equals(e.toolName()) && !e.isError()) planReady = true;
                }
                case AgentEvent.TurnComplete e -> {
                    if (!streamBuf.isEmpty()) {
                        chatMessages.add(new ChatMessage("assistant", streamBuf.toString()));
                        streamBuf.setLength(0);
                    }
                    commitToolBlocks();
                }
                case AgentEvent.LoopComplete e -> {
                    loopDone = true;
                    if (!streamBuf.isEmpty()) {
                        chatMessages.add(new ChatMessage("assistant", streamBuf.toString()));
                        streamBuf.setLength(0);
                    }
                    commitToolBlocks();
                    double totalTime = (System.currentTimeMillis() - thinkingStartMs) / 1000.0;
                    String pastVerb = SpinnerVerbs.pastTense(thinkingVerb);
                    chatMessages.add(new ChatMessage("thinking",
                            "✻ %s for %.1fs".formatted(pastVerb, totalTime)));
                    fireHook(HookEngine.EventName.TURN_END, null, null);
                }
                case AgentEvent.UsageEvent e -> {
                    totalInput = e.inputTokens();
                    totalOutput = e.outputTokens();
                }
                case AgentEvent.ErrorEvent e ->
                        chatMessages.add(new ChatMessage("error", e.message()));
                case AgentEvent.CompactEvent e ->
                        chatMessages.add(new ChatMessage("system", "⟳ " + e.message()));
                case AgentEvent.RetryEvent e -> {
                    String msg = "↻ Retrying: " + e.reason();
                    if (e.waitMs() > 0) msg += " (waiting %dms)".formatted(e.waitMs());
                    chatMessages.add(new ChatMessage("system", msg));
                }
                case AgentEvent.PermissionRequestEvent e -> {
                    permDialog = true;
                    permToolName = e.toolName();
                    permDesc = e.description();
                    permCursor = 0;
                    pendingPermission = e.future();
                }
                case AgentEvent.AskUserRequestEvent e -> {
                    askUserDialogState.activate(e.questions());
                    askUserFuture = e.future();
                }
            }
        }

        if (!userScrolled) {
            scrollOffset = 0;
        }

        if (loopDone) {
            streaming = false;
            agentQueue = null;
            permDialog = false;
            pendingPermission = null;
            if (askUserFuture != null) {
                askUserDialogState.reset();
                askUserFuture = null;
            }
            if (interruptRequested) {
                chatMessages.add(new ChatMessage("system", "(response interrupted)"));
            } else {
                triggerMemoryExtraction();
            }
            if (!interruptRequested && planReady && permChecker != null && permChecker.getMode() == PermissionMode.PLAN) {
                try {
                    planForApproval = PlanFile.loadPlan();
                    if (!planForApproval.isBlank()) {
                        chatMessages.add(new ChatMessage("assistant", planForApproval));
                        planApprovalDialog.activate();
                    } else {
                        chatMessages.add(new ChatMessage("error", "The plan is empty."));
                    }
                } catch (java.io.IOException e) {
                    chatMessages.add(new ChatMessage("error", "Could not read the plan: " + e.getMessage()));
                }
            }
            planReady = false;
            interruptRequested = false;
            setSkillToolFilter(null);
            if (teamManager != null) {
                var mailboxPoll = Command.tick(Duration.ofSeconds(2), t -> new MailboxPollMessage());
                return UpdateResult.from(this, mailboxPoll);
            }
            return UpdateResult.from(this);
        }

        Command pollCmd = Command.tick(POLL_INTERVAL, t -> new AgentEventMessage());
        return UpdateResult.from(this, pollCmd);
    }

    private void fireHook(HookEngine.EventName event, String toolName, Map<String, Object> args) {
        if (hookEngine == null) return;
        var ctx = new HookEngine.HookContext(event, toolName, args, null, null, null);
        hookEngine.runHooks(ctx);
    }

    private String buildMemorySection() {
        if (memoryManager == null) return "";
        var memories = memoryManager.getMemories();
        if (memories.isEmpty()) return "";
        var sb = new StringBuilder("# Auto Memory\n\n");
        for (String mem : memories) {
            sb.append(mem).append("\n\n");
        }
        return sb.toString();
    }

    private void triggerMemoryExtraction() {
        if (memoryManager == null || client == null) return;
        if (!memoryManager.shouldExtract()) return;
        var snapshot = conversation.getMessages();
        Thread.startVirtualThread(() -> memoryManager.extract(client, snapshot));
    }

    // ────────────────────────────────────────────────────────────────────
    // Memory recall prefetch
    // ────────────────────────────────────────────────────────────────────

    /**
     * Runs the recall selector in a virtual thread and returns a future
     * that will complete with the rendered system-reminder string (or ""
     * if nothing was selected / selector timed out). Fires a fresh
     * side-query LlmClient per call so the selector's SYSTEM prompt is
     * independent of the main conversation's system prompt.
     */
    private CompletableFuture<String> prefetchRelevantMemories(String query) {
        if (memoryManager == null || selectedProvider == null) {
            return CompletableFuture.completedFuture("");
        }
        var provider = selectedProvider;
        var userDir = memoryManager.userMemDir();
        var projectDir = memoryManager.projectMemDir();

        return CompletableFuture.supplyAsync(() -> {
            MemoryRecall.SelectorFn selector = (systemPrompt, userMessage) -> {
                LlmClient sideClient = LlmClient.create(provider, systemPrompt);
                ConversationManager miniConv = new ConversationManager();
                miniConv.addUserMessage(userMessage);
                BlockingQueue<com.mewcode.llm.StreamEvent> events = sideClient.stream(miniConv, null);
                var sb = new StringBuilder();
                try {
                while (true) {
                    var event = events.take();
                    if (event instanceof com.mewcode.llm.StreamEvent.TextDelta td) {
                        sb.append(td.text());
                    } else if (event instanceof com.mewcode.llm.StreamEvent.StreamEnd
                            || event instanceof com.mewcode.llm.StreamEvent.Error) {
                        break;
                    }
                }
                return sb.toString();
                } finally {
                    com.mewcode.EventQueue.cancel(events);
                }
            };
            var results = MemoryRecall.findRelevantMemories(
                    query, userDir, projectDir, null, null, selector);
            return MemoryRecall.renderReminder(results);
        }, runnable -> {
            // Run on a virtual thread with 8s timeout.
            Thread t = Thread.ofVirtual().name("memory-recall-prefetch").start(runnable);
            Thread.ofVirtual().start(() -> {
                try {
                    if (!t.join(java.time.Duration.ofSeconds(8))) {
                        t.interrupt();
                    }
                } catch (InterruptedException ignored) {}
            });
        });
    }

    /**
     * Waits up to 3 seconds for the prefetch future to produce a rendered
     * reminder, then injects it as a system-reminder on the given
     * conversation. If the timeout fires first, the prefetch keeps running
     * but its result is dropped — recall is best-effort and must not stall
     * the user's main request.
     */
    private static void collectPrefetchedRecall(
            ConversationManager conv, CompletableFuture<String> prefetchFuture) {
        if (conv == null || prefetchFuture == null) return;
        try {
            String reminder = prefetchFuture.get(3, TimeUnit.SECONDS);
            if (reminder != null && !reminder.isEmpty()) {
                conv.addSystemReminder(reminder);
            }
        } catch (Exception ignored) {
            // Timeout or error — recall is best-effort, don't block the user.
        }
    }

    // ────────────────────────────────────────────────────────────────────
    // Tool block management
    // ────────────────────────────────────────────────────────────────────

    private static final Set<String> COLLAPSIBLE_TOOLS = Set.of(
            "ReadFile", "Glob", "Grep", "ToolSearch");

    private static boolean isCollapsibleTool(String name) {
        return COLLAPSIBLE_TOOLS.contains(name);
    }

    private void commitToolBlocks() {
        if (toolBlocks.isEmpty()) return;

        var visibleTools = new ArrayList<ChatMessage.ToolBlockInfo>();
        var collapsedTools = new ArrayList<ChatMessage.ToolBlockInfo>();

        for (var tb : toolBlocks) {
            if ("Agent".equals(tb.toolName()) && activeSubAgent != null) {
                if (!activeSubAgent.done) {
                    activeSubAgent.done = true;
                    activeSubAgent.toolCount = activeSubAgent.toolUses.size();
                    double total = 0;
                    for (var tu : activeSubAgent.toolUses) total += tu.elapsed();
                    activeSubAgent.totalTime = total;
                }
                var msg = new ChatMessage("sub_agent", null);
                msg.subAgentBlock = activeSubAgent;
                msg.expanded = false;
                chatMessages.add(msg);
                activeSubAgent = null;
            } else if (isCollapsibleTool(tb.toolName())) {
                collapsedTools.add(tb);
            } else {
                visibleTools.add(tb);
            }
        }

        for (var tb : visibleTools) {
            chatMessages.add(new ChatMessage("tool_visible",
                    renderToolBlockText(tb), List.of(tb)));
        }

        if (!collapsedTools.isEmpty()) {
            var msg = new ChatMessage("tool_collapsed", null, new ArrayList<>(collapsedTools));
            msg.expanded = false;
            chatMessages.add(msg);
        }

        toolBlocks.clear();
        toolBlockIndexes.clear();
    }

    private void interruptResponse() {
        interruptRequested = true;
        com.mewcode.EventQueue.cancel(agentQueue);
    }

    private static String renderToolBlockText(ChatMessage.ToolBlockInfo tb) {
        String title = formatToolTitle(tb.toolName(),
                tb.args() != null ? tb.args() : Map.of());
        if (tb.isError()) {
            return "✗ %s (%.1fs)".formatted(title, tb.elapsed());
        }
        return "✓ %s (%.1fs)".formatted(title, tb.elapsed());
    }

    private static String renderToolGroupSummary(List<ChatMessage.ToolBlockInfo> tools) {
        double totalElapsed = 0;
        int errors = 0;
        for (var tb : tools) {
            totalElapsed += tb.elapsed();
            if (tb.isError()) errors++;
        }
        if (errors > 0) {
            return "● Done (%d tool uses · %d errors · %.1fs)".formatted(
                    tools.size(), errors, totalElapsed);
        }
        return "● Done (%d tool uses · %.1fs)".formatted(tools.size(), totalElapsed);
    }

    private String renderToolBlock(ChatMessage.ToolBlockInfo tb) {
        String title = formatToolTitle(tb.toolName(),
                tb.args() != null ? tb.args() : Map.of());
        if (tb.loading()) {
            return Styles.toolRunning.render("  ● %s …".formatted(title));
        }
        if (tb.isError()) {
            return Styles.toolError.render("  ✗ %s — error (%.1fs)".formatted(title, tb.elapsed()));
        }
        return Styles.toolDone.render("  ✓ %s (%.1fs)".formatted(title, tb.elapsed()));
    }

    // ────────────────────────────────────────────────────────────────────
    // Sub-agent display
    // ────────────────────────────────────────────────────────────────────

    private void handleSubAgentProgress(SubAgentProgress progress) {
        subAgentProgressQueue.add(progress);
        if (program != null) {
            program.send(new AgentEventMessage());
        }
    }

    private void drainSubAgentProgress() {
        SubAgentProgress progress;
        while ((progress = subAgentProgressQueue.poll()) != null) {
            if (progress.done()) {
                if (activeSubAgent != null) {
                    activeSubAgent.done = true;
                    activeSubAgent.toolCount = progress.toolCount();
                    activeSubAgent.totalTime = progress.totalTime();
                }
            } else {
                if (activeSubAgent == null || activeSubAgent.done) {
                    activeSubAgent = new ChatMessage.SubAgentBlockState();
                    activeSubAgent.desc = progress.description();
                    activeSubAgent.agentType = progress.agentType();
                }
                if (progress.toolName() != null) {
                    activeSubAgent.toolUses.add(new ChatMessage.ToolBlockInfo(
                            progress.toolName(), Map.of(), progress.toolOutput(),
                            progress.toolError(), 0, false, false));
                }
            }
        }
    }

    private String renderSubAgentBlock(ChatMessage.SubAgentBlockState sab, boolean expanded) {
        var sb = new StringBuilder();
        String label = sab.agentType != null && !sab.agentType.isEmpty()
                ? sab.agentType.substring(0, 1).toUpperCase() + sab.agentType.substring(1)
                : "Agent";
        sb.append(Styles.aiMarker.render("● %s(%s)".formatted(label, sab.desc)));
        sb.append("\n");

        if (sab.done) {
            if (expanded) {
                for (var tu : sab.toolUses) {
                    String title = formatToolTitle(tu.toolName(),
                            tu.args() != null ? tu.args() : Map.of());
                    String line = "     %s (%.1fs)".formatted(title, tu.elapsed());
                    sb.append(tu.isError()
                            ? Styles.toolError.render(line)
                            : Styles.toolDone.render(line));
                    sb.append("\n");
                }
            } else {
                sb.append(Styles.toolDone.render("  ⎿  Done (%d tool uses · %.1fs)".formatted(
                        sab.toolCount, sab.totalTime)));
                sb.append(Styles.toolDetail.render("  (ctrl+o to expand)"));
                sb.append("\n");
            }
        } else {
            int n = sab.toolUses.size();
            if (n > 0) {
                var last = sab.toolUses.get(n - 1);
                sb.append(Styles.toolDone.render("  ⎿  %s".formatted(
                        formatToolTitle(last.toolName(),
                                last.args() != null ? last.args() : Map.of()))));
                sb.append("\n");
            }
            if (n > 1) {
                sb.append(Styles.toolDetail.render("     … +%d tool uses (ctrl+o to expand)".formatted(n - 1)));
                sb.append("\n");
            }
            sb.append(Styles.toolDetail.render("     Running…"));
            sb.append("\n");
        }
        sb.append("\n");
        return sb.toString();
    }

    // ────────────────────────────────────────────────────────────────────
    // Teammate spinner tree
    // ────────────────────────────────────────────────────────────────────

    private String renderTeammateTree() {
        var progressList = teamManager.getAllTeammateProgress();
        if (progressList.isEmpty()) return "";

        var sb = new StringBuilder();
        sb.append("\n");
        // Leader line
        sb.append("  ┌─ ").append(Styles.cyan("team-lead"))
          .append(": ").append(Styles.dim(thinkingVerb + "…"));
        if (totalInput + totalOutput > 0) {
            sb.append(Styles.dim(" · " + TeammateProgress.formatTokens(totalInput + totalOutput) + " tokens"));
        }
        sb.append("\n");

        // Teammate lines
        for (int i = 0; i < progressList.size(); i++) {
            var p = progressList.get(i);
            boolean isLast = (i == progressList.size() - 1);
            String connector = isLast ? "  └─ " : "  ├─ ";

            sb.append(connector).append(Styles.cyan("@" + p.getName())).append(": ");

            switch (p.getStatus()) {
                case "completed" -> sb.append(Styles.green("completed"));
                case "failed" -> sb.append(Styles.red("failed"));
                case "stopped" -> sb.append(Styles.yellow("stopped"));
                case "idle" -> sb.append(Styles.dim("idle"));
                default -> sb.append(Styles.dim(p.getActivitySummary() + "..."));
            }

            sb.append(Styles.dim(" · " + p.getToolUseCount() + " tools · "
                    + TeammateProgress.formatTokens(p.getTokenCount()) + " tokens"));
            sb.append("\n");
        }

        return sb.toString();
    }

    // ────────────────────────────────────────────────────────────────────
    // Plan approval
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handlePlanApprovalKey(KeyPressMessage kpm) {
        var result = planApprovalDialog.handleKey(kpm.key());
        if (result == null) return UpdateResult.from(this);

        String approvedPlan = planForApproval;
        planForApproval = null;
        return switch (result.type()) {
            case YOLO, MANUAL -> {
                boolean autoApprove = result.type() == PlanApprovalDialog.Result.YOLO;
                permChecker.setMode(autoApprove ? PermissionMode.BYPASS : PermissionMode.DEFAULT);
                PlanFile.resetPlanPath();
                chatMessages.add(new ChatMessage("system", autoApprove
                        ? "Plan approved. Entered YOLO mode."
                        : "Plan approved. Edits require confirmation."));
                inputBuffer.setLength(0);
                inputBuffer.append("Implement the approved plan:\n\n").append(approvedPlan);
                yield sendUserMessage();
            }
            case FEEDBACK -> {
                inputBuffer.setLength(0);
                inputBuffer.append(result.feedback());
                yield sendUserMessage();
            }
            case CANCEL -> UpdateResult.from(this);
        };
    }

    // ────────────────────────────────────────────────────────────────────
    // Task notifications
    // ────────────────────────────────────────────────────────────────────

    private static String toolPathLabel(Object value, String fallback) {
        if (!(value instanceof String path) || path.isBlank()) return fallback;
        try {
            Path name = Path.of(path).getFileName();
            return name == null ? path : name.toString();
        } catch (java.nio.file.InvalidPathException e) {
            return fallback;
        }
    }

    private static String formatToolTitle(String toolName, Map<String, Object> args) {
        if (args == null || args.isEmpty()) return toolName;
        return switch (toolName) {
            case "ReadFile" -> {
                var p = args.get("file_path");
                yield "Read " + (toolPathLabel(p, toolName));
            }
            case "WriteFile" -> {
                var p = args.get("file_path");
                var content = args.get("content");
                String name = toolPathLabel(p, "file");
                int lines = content instanceof String s ? s.split("\n", -1).length : 0;
                yield lines > 0 ? "Write %s (%d lines)".formatted(name, lines) : "Write " + name;
            }
            case "EditFile" -> {
                var p = args.get("file_path");
                yield "Edit " + (toolPathLabel(p, toolName));
            }
            case "Bash" -> {
                var cmd = args.get("command");
                if (cmd == null) yield toolName;
                String s = cmd.toString();
                yield s.length() > 50 ? "Bash: " + s.substring(0, 47) + "…" : "Bash: " + s;
            }
            case "Glob" -> "Glob: " + args.getOrDefault("pattern", "");
            case "Grep" -> "Grep: " + args.getOrDefault("pattern", "");
            default -> toolName;
        };
    }

    // ────────────────────────────────────────────────────────────────────
    // Resume screen
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handleResumeKey(KeyPressMessage kpm) {
        String key = kpm.key();
        return switch (key) {
            case "up", "k" -> { if (resumeCursor > 0) resumeCursor--; yield UpdateResult.from(this); }
            case "down", "j" -> { if (resumeCursor < resumeFiltered.size() - 1) resumeCursor++; yield UpdateResult.from(this); }
            case "escape" -> { state = AppState.CHAT; yield UpdateResult.from(this); }
            case "enter" -> {
                if (!resumeFiltered.isEmpty()) {
                    var session = resumeFiltered.get(resumeCursor);
                    var messages = SessionManager.loadSession(System.getProperty("user.dir"), session.id());
                    sessionId = session.id();
                    // Keep the Agent's session log pointer in sync so a later
                    // compaction writes its boundary into this same file (chained
                    // resume); the fileHistory pointer follows too.
                    if (agent != null) {
                        agent.setSessionId(sessionId);
                        bindFileHistory(System.getProperty("user.dir"), sessionId);
                    }
                    mcpInstructionsOk = false;

                    // Compaction-aware rebuild: when the session has a
                    // compact_boundary, the live conversation is the compacted
                    // state (summary + kept tail + messages appended after the
                    // boundary); the pre-compaction prefix stays in the file for
                    // audit but is not replayed. Without a boundary (old sessions)
                    // everything replays verbatim.
                    conversation = SessionManager.rebuildConversation(messages);
                    if (agent != null) {
                        try {
                            var dir = SessionManager.sessionDataDir(System.getProperty("user.dir"), sessionId);
                            var records = com.mewcode.toolresult.ReplacementRecordsIO.load(dir);
                            agent.setReplacementState(com.mewcode.toolresult.ContentReplacementLifecycle.reconstruct(
                                    conversation.getMessages(), records, null));
                        } catch (java.io.IOException ignored) {
                            // The saved conversation retains the original tool result text.
                        }
                    }
                    var scan = SessionManager.findLastCompactBoundary(messages);
                    chatMessages.clear();
                    if (scan.found()) {
                        chatMessages.add(new ChatMessage("user", scan.boundary().summary()));
                        for (var k : scan.boundary().keep()) {
                            if (k.content() != null && !k.content().isBlank()) chatMessages.add(new ChatMessage(k.role(), k.content()));
                        }
                        for (var msg : scan.after()) {
                            if (!msg.content().isBlank() && !msg.isCompactBoundary()) chatMessages.add(new ChatMessage(msg.role(), msg.content()));
                        }
                        chatMessages.add(new ChatMessage("system",
                                "Resumed session %s from compacted state (summary + %d kept + %d newer messages)"
                                        .formatted(session.id(), scan.boundary().keep().size(), scan.after().size())));
                    } else {
                        for (var msg : messages) {
                            if (!msg.content().isBlank() && !msg.isCompactBoundary()) chatMessages.add(new ChatMessage(msg.role(), msg.content()));
                        }
                        chatMessages.add(new ChatMessage("system",
                                "Resumed session " + session.id() + " (%d messages)".formatted(messages.size())));
                    }
                }
                state = AppState.CHAT;
                yield UpdateResult.from(this);
            }
            case "backspace", "ctrl+h" -> {
                if (!resumeSearch.isEmpty()) {
                    resumeSearch = resumeSearch.substring(0, resumeSearch.length() - 1);
                    filterResumeSessions();
                }
                yield UpdateResult.from(this);
            }
            default -> {
                char[] runes = kpm.runes();
                if (runes != null && runes.length > 0) {
                    for (char ch : runes) if (ch >= 32) resumeSearch += ch;
                    filterResumeSessions();
                }
                yield UpdateResult.from(this);
            }
        };
    }

    private void filterResumeSessions() {
        if (resumeSearch.isEmpty()) {
            resumeFiltered = new ArrayList<>(resumeSessions);
        } else {
            String lower = resumeSearch.toLowerCase();
            resumeFiltered = resumeSessions.stream()
                    .filter(s -> s.firstMessage().toLowerCase().contains(lower)
                            || s.id().contains(lower))
                    .toList();
        }
        resumeCursor = 0;
    }

    private String viewResume() {
        var sb = new StringBuilder();
        sb.append(renderBanner());
        sb.append("\n\n");
        sb.append(Styles.selectLabel.render("  Resume a Session"));
        sb.append("\n");
        if (!resumeSearch.isEmpty()) {
            sb.append(Styles.statusBar.render("  Search: " + resumeSearch + "█"));
            sb.append("\n");
        }
        sb.append("\n");

        if (resumeFiltered.isEmpty()) {
            sb.append(Styles.statusBar.render("  No sessions found."));
            sb.append("\n");
        } else {
            int start = Math.max(0, resumeCursor - 5);
            int end = Math.min(resumeFiltered.size(), start + 12);
            for (int i = start; i < end; i++) {
                var s = resumeFiltered.get(i);
                String marker = i == resumeCursor ? " ❯ " : "   ";
                var style = i == resumeCursor ? Styles.selectedItem : Styles.normalItem;
                String preview = s.firstMessage().length() > 50
                        ? s.firstMessage().substring(0, 47) + "..."
                        : s.firstMessage();
                String meta = "%s · %d msgs".formatted(s.id(), s.messageCount());
                sb.append(style.render(marker + preview));
                sb.append("\n");
                sb.append(Styles.statusBar.render("     " + meta));
                sb.append("\n");
            }
        }

        sb.append("\n");
        sb.append(Styles.statusBar.render("  j/k to move · enter to resume · escape to cancel · type to search"));
        sb.append("\n");
        return sb.toString();
    }

    // ────────────────────────────────────────────────────────────────────
    // Permission dialog
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handlePermDialogKey(KeyPressMessage kpm) {
        String key = kpm.key();
        return switch (key) {
            case "up", "k" -> { if (permCursor > 0) permCursor--; yield UpdateResult.from(this); }
            case "down", "j" -> { if (permCursor < 2) permCursor++; yield UpdateResult.from(this); }
            case "enter" -> {
                var response = switch (permCursor) {
                    case 0 -> PermissionResponse.ALLOW;
                    case 1 -> PermissionResponse.ALLOW_ALWAYS;
                    default -> PermissionResponse.DENY;
                };
                if (pendingPermission != null) pendingPermission.complete(response);
                permDialog = false;
                pendingPermission = null;
                yield UpdateResult.from(this);
            }
            case "escape" -> {
                if (pendingPermission != null) pendingPermission.complete(PermissionResponse.DENY);
                permDialog = false;
                pendingPermission = null;
                yield UpdateResult.from(this);
            }
            default -> UpdateResult.from(this);
        };
    }

    // ────────────────────────────────────────────────────────────────────
    // Rewind dialog
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handleRewindKey(KeyPressMessage kpm) {
        String key = kpm.key();
        if (rewindPhase == 0) {
            return switch (key) {
                case "escape" -> { rewindDialog = false; yield UpdateResult.from(this); }
                case "up", "k" -> { if (rewindCursor > 0) rewindCursor--; yield UpdateResult.from(this); }
                case "down", "j" -> { if (rewindCursor < rewindSnapshots.size() - 1) rewindCursor++; yield UpdateResult.from(this); }
                case "enter" -> { rewindPhase = 1; rewindOptionCursor = 0; yield UpdateResult.from(this); }
                default -> UpdateResult.from(this);
            };
        }
        // Phase 1: option selection
        return switch (key) {
            case "escape" -> { rewindPhase = 0; yield UpdateResult.from(this); }
            case "up", "k" -> { if (rewindOptionCursor > 0) rewindOptionCursor--; yield UpdateResult.from(this); }
            case "down", "j" -> { if (rewindOptionCursor < REWIND_OPTIONS.length - 1) rewindOptionCursor++; yield UpdateResult.from(this); }
            case "enter" -> executeRewindOption();
            default -> UpdateResult.from(this);
        };
    }

    private UpdateResult<MewCodeModel> executeRewindOption() {
        var snap = rewindSnapshots.get(rewindCursor);
        switch (rewindOptionCursor) {
            case 0 -> { // Restore code and conversation
                var changed = fileHistory.rewind(rewindCursor);
                conversation.truncateTo(snap.messageIndex());
                chatMessages.clear();
                chatMessages.add(new ChatMessage("system",
                        "⟲ Rewound to checkpoint %d. Restored %d file(s) and conversation.".formatted(
                                rewindCursor + 1, changed.size())));
            }
            case 1 -> { // Restore conversation only
                conversation.truncateTo(snap.messageIndex());
                chatMessages.clear();
                chatMessages.add(new ChatMessage("system",
                        "⟲ Rewound conversation to checkpoint %d. Files unchanged.".formatted(rewindCursor + 1)));
            }
            case 2 -> { // Restore code only
                var changed = fileHistory.rewind(rewindCursor);
                chatMessages.add(new ChatMessage("system",
                        "⟲ Restored %d file(s) to checkpoint %d. Conversation unchanged.".formatted(
                                changed.size(), rewindCursor + 1)));
            }
            case 3 -> { // Never mind
                rewindDialog = false;
                rewindPhase = 0;
                return UpdateResult.from(this);
            }
        }
        rewindDialog = false;
        rewindPhase = 0;
        return UpdateResult.from(this);
    }

    // ────────────────────────────────────────────────────────────────────
    // AskUser dialog
    // ────────────────────────────────────────────────────────────────────

    private UpdateResult<MewCodeModel> handleAskUserDialogKey(KeyPressMessage kpm) {
        var result = askUserDialogState.handleKey(kpm.key());
        if (result != null) {
            if (askUserFuture != null) {
                askUserFuture.complete(result);
                askUserFuture = null;
            }
        }
        return UpdateResult.from(this);
    }

    // ────────────────────────────────────────────────────────────────────
    // Chat view rendering
    // ────────────────────────────────────────────────────────────────────

    private String viewChat() {
        var sb = new StringBuilder();
        boolean hasMessages = !chatMessages.isEmpty() || streaming;

        if (!hasMessages || !userHasSentMessage) {
            sb.append(renderBanner());
            sb.append("\n\n");
        }

        // ── Messages (with scroll support) ──────────────────────────────
        int startIdx = 0;
        int endIdx = chatMessages.size();
        if (scrollOffset > 0) {
            endIdx = Math.max(0, chatMessages.size() - scrollOffset);
            startIdx = Math.max(0, endIdx - Math.max(height - 8, 5));
        }

        for (int idx = startIdx; idx < endIdx; idx++) {
            var msg = chatMessages.get(idx);
            switch (msg.role) {
                case "user" -> {
                    sb.append(Styles.prompt.render("❯ "));
                    sb.append(Styles.userText.render(msg.content));
                    sb.append("\n\n");
                }
                case "assistant" -> {
                    sb.append(Styles.aiMarker.render("● "));
                    sb.append(MarkdownRenderer.render(msg.content, width));
                    sb.append("\n");
                }
                case "thinking" -> {
                    if (msg.content != null) {
                        sb.append(Styles.toolDetail.render("  "));
                        String preview = msg.content.length() > 80
                                ? msg.content.substring(0, 77) + "..."
                                : msg.content;
                        sb.append(Styles.toolDetail.render(preview));
                        sb.append("\n");
                    }
                }
                case "tool" -> {
                    sb.append(Styles.toolRunning.render("  " + msg.content));
                    sb.append("\n");
                }
                case "tool_visible" -> {
                    sb.append("  ");
                    if (msg.content != null && msg.content.startsWith("✗")) {
                        sb.append(Styles.toolError.render(msg.content));
                    } else {
                        sb.append(Styles.toolDone.render(msg.content));
                    }
                    sb.append("\n");
                }
                case "tool_collapsed" -> {
                    if (msg.toolGroup != null) {
                        if (msg.expanded) {
                            for (var tb : msg.toolGroup) {
                                sb.append("  ");
                                String text = renderToolBlockText(tb);
                                sb.append(tb.isError()
                                        ? Styles.toolError.render(text)
                                        : Styles.toolDone.render(text));
                                sb.append("\n");
                            }
                        } else {
                            sb.append(Styles.toolDone.render("  " + renderToolGroupSummary(msg.toolGroup)));
                            sb.append(Styles.toolDetail.render("  (ctrl+o to expand)"));
                            sb.append("\n");
                        }
                    }
                }
                case "tool_group" -> {
                    if (msg.expanded && msg.toolGroup != null) {
                        for (var tb : msg.toolGroup) {
                            sb.append("  ");
                            String text = renderToolBlockText(tb);
                            sb.append(tb.isError()
                                    ? Styles.toolError.render(text)
                                    : Styles.toolDone.render(text));
                            sb.append("\n");
                        }
                    } else if (msg.toolGroup != null) {
                        sb.append(Styles.toolDone.render("  " + renderToolGroupSummary(msg.toolGroup)));
                        sb.append(Styles.toolDetail.render("  (ctrl+o to expand)"));
                        sb.append("\n");
                    }
                }
                case "sub_agent" -> {
                    if (msg.subAgentBlock != null) {
                        sb.append(renderSubAgentBlock(msg.subAgentBlock, msg.expanded));
                    }
                }
                case "system" -> {
                    sb.append(Styles.system.render("  " + msg.content));
                    sb.append("\n");
                }
                case "error" -> {
                    sb.append(Styles.error.render("  ✖ " + msg.content));
                    sb.append("\n");
                }
                default -> {
                    sb.append("  " + msg.content);
                    sb.append("\n");
                }
            }
        }

        // ── Active tool blocks (in progress) ────────────────────────────
        for (var tb : toolBlocks) {
            if ("Agent".equals(tb.toolName()) && activeSubAgent != null) {
                continue;
            }
            sb.append(renderToolBlock(tb));
            sb.append("\n");
        }

        // ── Active sub-agent (in progress) ──────────────────────────────
        if (activeSubAgent != null && !activeSubAgent.done) {
            sb.append(renderSubAgentBlock(activeSubAgent, false));
        }

        // ── Streaming buffer (in-progress text) ─────────────────────────
        if (streaming && !streamBuf.isEmpty()) {
            sb.append(Styles.aiMarker.render("● "));
            sb.append(Styles.streamingText.render(streamBuf.toString()));
            sb.append("\n");
        }

        // ── Persistent spinner (runs until LoopComplete) ─────────────────
        if (streaming) {
            double elapsed = (System.currentTimeMillis() - thinkingStartMs) / 1000.0;
            String frame = SPINNER_FRAMES[spinnerFrame % SPINNER_FRAMES.length];
            sb.append(Styles.thinking.render("  %s %s…  (%.0fs)".formatted(frame, thinkingVerb, elapsed)));
            sb.append("\n");
            // ── Teammate spinner tree (shown below lead spinner) ──────
            sb.append(renderTeammateTree());
        }

        // ── Permission dialog overlay ────────────────────────────────────
        if (permDialog) {
            sb.append("\n");
            sb.append(Styles.permBorder.render("  ┌─ Permission Required ─────────────────┐"));
            sb.append("\n");
            sb.append(Styles.permBorder.render("  │ "));
            sb.append(permToolName);
            sb.append("\n");
            sb.append(Styles.permDim.render("  │ " + permDesc));
            sb.append("\n");
            sb.append(Styles.permBorder.render("  │"));
            sb.append("\n");
            String[] options = {"Yes", "Yes, don't ask again", "No"};
            for (int i = 0; i < options.length; i++) {
                String marker = i == permCursor ? " ❯ " : "   ";
                var style = i == permCursor ? Styles.selectedItem : Styles.normalItem;
                sb.append(style.render("  │" + marker + options[i]));
                sb.append("\n");
            }
            sb.append(Styles.permBorder.render("  └─────────────────────────────────────────┘"));
            sb.append("\n");
        }

        // ── Rewind dialog overlay ────────────────────────────────────────
        if (rewindDialog && rewindSnapshots != null) {
            sb.append("\n");
            sb.append(Styles.selectedItem.render("  ⟲ Rewind to checkpoint"));
            sb.append("\n\n");

            if (rewindPhase == 0) {
                int maxVisible = 8;
                int start = Math.max(0, rewindCursor - maxVisible + 1);
                int end = Math.min(start + maxVisible, rewindSnapshots.size());
                for (int i = start; i < end; i++) {
                    var snap = rewindSnapshots.get(i);
                    String marker = i == rewindCursor ? " ❯ " : "   ";
                    var style = i == rewindCursor ? Styles.selectedItem : Styles.normalItem;
                    String label = snap.userText();
                    if (label.length() > 50) label = label.substring(0, 50) + "…";
                    long secs = java.time.Duration.between(snap.timestamp(), java.time.Instant.now()).getSeconds();
                    sb.append(style.render("%s[%d] %s (%ds ago, %d file(s))".formatted(
                            marker, i + 1, label, secs, snap.backups().size())));
                    sb.append("\n");
                }
                sb.append("\n");
                sb.append(Styles.normalItem.render("  ↑/↓ navigate · enter select · esc cancel"));
            } else {
                var snap = rewindSnapshots.get(rewindCursor);
                String label = snap.userText();
                if (label.length() > 50) label = label.substring(0, 50) + "…";
                long secs = java.time.Duration.between(snap.timestamp(), java.time.Instant.now()).getSeconds();
                sb.append(Styles.normalItem.render("  Selected: [%d] %s (%ds ago, %d file(s))".formatted(
                        rewindCursor + 1, label, secs, snap.backups().size())));
                sb.append("\n\n");
                for (int i = 0; i < REWIND_OPTIONS.length; i++) {
                    String marker = i == rewindOptionCursor ? " ❯ " : "   ";
                    var style = i == rewindOptionCursor ? Styles.selectedItem : Styles.normalItem;
                    sb.append(style.render(marker + REWIND_OPTIONS[i]));
                    sb.append("\n");
                }
                sb.append("\n");
                sb.append(Styles.normalItem.render("  ↑/↓ navigate · enter select · esc back"));
            }
            sb.append("\n");
        }

        // ── AskUser dialog overlay ───────────────────────────────────────
        if (askUserDialogState.isActive()) {
            sb.append("\n");
            sb.append(askUserDialogState.render(width));
        }

        // ── Plan approval dialog overlay ─────────────────────────────────
        if (planApprovalDialog.isActive()) {
            sb.append("\n");
            sb.append(planApprovalDialog.render());
        }

        // ── Separator ───────────────────────────────────────────────────
        String sep = "─".repeat(Math.max(width - 2, 20));
        sb.append(Styles.separator.render(sep));
        sb.append("\n");

        // ── Input area ──────────────────────────────────────────────────
        if (streaming) {
            // Input disabled during streaming; spinner is in chat content above
        } else {
            if (inputBuffer.isEmpty()) {
                sb.append(Styles.prompt.render("❯ "));
                sb.append(Styles.placeholder.render("Send a message..."));
                sb.append("\n");
            } else {
                String[] inputLines = inputBuffer.toString().split("\n", -1);
                for (int i = 0; i < inputLines.length; i++) {
                    if (i == 0) {
                        sb.append(Styles.prompt.render("❯ "));
                    } else {
                        sb.append("  ");
                    }
                    sb.append(inputLines[i]);
                    if (i == inputLines.length - 1) sb.append("█");
                    sb.append("\n");
                }
            }
        }
        if (streaming) sb.append("\n");

        // ── Slash menu (below input) ─────────────────────────────────────
        if (slashMenuOpen && !slashMatches.isEmpty()) {
            for (int i = 0; i < slashMatches.size() && i < 8; i++) {
                var cmd = slashMatches.get(i);
                String marker = i == slashCursor ? " ❯ " : "   ";
                var style = i == slashCursor ? Styles.selectedItem : Styles.normalItem;
                sb.append(style.render(marker + "/" + cmd.name() + " — " + cmd.description()));
                sb.append("\n");
            }
        }

        // ── @ file menu (below input) ────────────────────────────────────
        if (atMenuOpen && !atMatches.isEmpty()) {
            for (int i = 0; i < atMatches.size() && i < 8; i++) {
                String marker = i == atCursor ? " ❯ " : "   ";
                var style = i == atCursor ? Styles.selectedItem : Styles.normalItem;
                sb.append(style.render(marker + "@" + atMatches.get(i)));
                sb.append("\n");
            }
        }

        // ── Status bar ──────────────────────────────────────────────────
        sb.append(Styles.separator.render("─".repeat(Math.max(width, 20))));
        sb.append("\n");

        String modeStr;
        var modeStyle = Styles.modeDefault;
        if (permChecker != null) {
            var mode = permChecker.getMode();
            modeStr = switch (mode) {
                case DEFAULT -> "default";
                case ACCEPT_EDITS -> "accept-edits";
                case PLAN -> "plan";
                case BYPASS -> "YOLO";
            };
            modeStyle = switch (mode) {
                case DEFAULT -> Styles.modeDefault;
                case ACCEPT_EDITS -> Styles.modeAcceptEdits;
                case PLAN -> Styles.modePlan;
                case BYPASS -> Styles.modeBypass;
            };
        } else {
            modeStr = "default";
        }

        String left = modeStyle.render("  " + modeStr);
        if (permChecker != null && permChecker.getMode() != PermissionMode.DEFAULT) {
            left += Styles.toolDetail.render(" (shift+tab)");
        }

        // Active teammates indicator
        long activeTeammates = teamManager.getAllTeammateProgress().stream()
                .filter(p -> "running".equals(p.getStatus()))
                .count();
        String teammateStr = "";
        if (activeTeammates > 0) {
            teammateStr = " · " + activeTeammates + " teammate" + (activeTeammates > 1 ? "s" : "");
            left += Styles.cyan(teammateStr);
        }

        var rightParts = new StringBuilder();
        if (mcpConnecting) {
            rightParts.append(Styles.modePlan.render("MCP connecting… "));
        }
        String modelStr = selectedProvider != null ? selectedProvider.getModel() : "";
        if (!modelStr.isEmpty()) {
            rightParts.append(Styles.statusItem.render(modelStr));
        }

        int leftLen = modeStr.length() + 2 + (permChecker != null
                && permChecker.getMode() != PermissionMode.DEFAULT ? 12 : 0)
                + teammateStr.length();
        int rightLen = (mcpConnecting ? 17 : 0) + modelStr.length();
        int gap = Math.max(width - leftLen - rightLen - 2, 2);
        sb.append(left);
        sb.append(" ".repeat(gap));
        sb.append(rightParts);
        sb.append("\n");

        return sb.toString();
    }
}
