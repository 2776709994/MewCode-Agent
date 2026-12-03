package com.mewcode;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mewcode.agent.Agent;
import com.mewcode.agent.AgentEvent;
import com.mewcode.config.AppConfig;
import com.mewcode.config.ConfigLoader;
import com.mewcode.config.ProviderConfig;
import com.mewcode.conversation.ConversationManager;
import com.mewcode.llm.LlmClient;
import com.mewcode.llm.StreamEvent;
import com.mewcode.memory.MemoryManager;
import com.mewcode.permission.PermissionMode;
import com.mewcode.permission.PermissionResponse;
import com.mewcode.prompt.PromptBuilder;
import com.mewcode.session.SessionManager;
import com.mewcode.tool.ToolCategory;
import com.mewcode.tool.ToolRegistry;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class Cli {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HELP = """
            %s · Terminal coding agent

              [--config FILE] [--provider NAME]
              doctor [--probe] [--config FILE] [--provider NAME]
              exec [--config FILE] [--provider NAME] [--resume ID]
                   [--allow-edits] [--json] [--timeout SECONDS] -- PROMPT
              --help | --version

            doctor validates configuration locally. --probe sends a short test request.
            exec reads the current workspace. --allow-edits enables file edits.
            """.formatted(MewCode.NAME);

    private record Options(String command, String config, String provider, String resume,
                           boolean edits, boolean json, boolean probe, int timeout, String prompt) {}

    record Result(String sessionId, String output, int inputTokens, int outputTokens, String error) {}

    private Cli() {}

    static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, Path.of(System.getProperty("user.dir")).toAbsolutePath());
    }

    static int run(String[] args, PrintStream out, PrintStream err, Path root) {
        Options options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println("Use --help for command usage.");
            return 2;
        }
        if ("help".equals(options.command())) {
            out.print(HELP);
            return 0;
        }
        if ("version".equals(options.command())) {
            out.println(MewCode.NAME + " " + MewCode.VERSION);
            return 0;
        }

        try {
            AppConfig cfg = ConfigLoader.load(options.config());
            ProviderConfig provider = selectProvider(cfg.getProviders(), options.provider());
            return switch (options.command()) {
                case "doctor" -> doctor(provider, options.probe(), out, err);
                case "exec" -> runTask(provider, options, out, err, root);
                default -> {
                    MewCode.runInteractive(cfg, options.provider() == null ? null : provider);
                    yield 0;
                }
            };
        } catch (ConfigLoader.ConfigException | IllegalArgumentException e) {
            err.println("Configuration error: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("Interrupted");
            return 130;
        } catch (Exception e) {
            err.println("Run failed: " + e.getMessage());
            return 1;
        }
    }

    private static ProviderConfig selectProvider(List<ProviderConfig> providers, String requested) {
        if (requested == null) return providers.getFirst();
        return providers.stream().filter(provider -> provider.getName().equalsIgnoreCase(requested))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown provider: " + requested));
    }

    private static int doctor(ProviderConfig provider, boolean probe, PrintStream out, PrintStream err)
            throws InterruptedException {
        out.println("Java " + Runtime.version().feature());
        out.printf("Provider %s | protocol %s | model %s%n", provider.getName(), provider.getProtocol(), provider.getModel());
        if (provider.resolvedApiKey().isEmpty()) {
            err.println("No readable credential configured for " + provider.getName());
            return 1;
        }
        out.println("Credentials configured");
        if (!probe) return 0;

        var probeConversation = new ConversationManager();
        probeConversation.addUserMessage("Reply with OK.");
        var queue = LlmClient.create(provider, "").stream(probeConversation, List.of());
        boolean gotText = false;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        try {
            while (true) {
                var event = queue.poll(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (event == null) {
                    err.println("Live provider check timed out");
                    return 124;
                }
                if (event instanceof StreamEvent.TextDelta text && !text.text().isBlank()) gotText = true;
                if (event instanceof StreamEvent.Error error) {
                    err.println(error.message());
                    return 1;
                }
                if (event instanceof StreamEvent.StreamEnd) {
                    if (gotText) out.println("Live streaming check passed");
                    else err.println("Live check ended without text");
                    return gotText ? 0 : 1;
                }
            }
        } finally {
            EventQueue.cancel(queue);
        }
    }

    private static int runTask(ProviderConfig provider, Options options, PrintStream out, PrintStream err, Path root)
            throws Exception {
        String session = options.resume() == null ? SessionManager.newId() : options.resume();
        ConversationManager conversation = new ConversationManager();
        if (options.resume() != null) {
            var saved = SessionManager.loadSession(root.toString(), session);
            if (saved.isEmpty()) {
                err.println("Session not found: " + session);
                return 1;
            }
            conversation = SessionManager.rebuildConversation(saved);
        }
        var prompt = PromptBuilder.buildSystemPrompt(PromptBuilder.detectEnvironment(provider.getModel(), root),
                new PromptBuilder.BuildOptions(null));
        var available = ToolRegistry.createDefault();
        var tools = new ToolRegistry();
        available.listTools().stream()
                .filter(tool -> tool.category() == ToolCategory.READ
                        || options.edits() && tool.category() == ToolCategory.WRITE)
                .forEach(tools::register);
        var agent = new Agent(LlmClient.create(provider, prompt), tools, provider.getProtocol(), provider);
        agent.setWorkDir(root.toString());
        agent.setSessionId(session);
        agent.setInstructions(MemoryManager.loadInstructions(root.toString()));
        agent.setMaxIterations(30);
        agent.setHeadlessMode(options.edits() ? PermissionMode.ACCEPT_EDITS : PermissionMode.PLAN);
        conversation.addUserMessage(options.prompt());
        SessionManager.saveMessage(root.toString(), session, "user", options.prompt());

        var queue = agent.run(conversation);
        var response = new StringBuilder();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(options.timeout());
        String failure = null;
        int input = 0;
        int output = 0;
        int exit = 0;
        try {
            while (true) {
                var event = queue.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (event == null) {
                    failure = "Agent timed out after " + options.timeout() + "s";
                    exit = 124;
                    break;
                }
                switch (event) {
                    case AgentEvent.StreamText text -> response.append(safeTerminalText(text.text()));
                    case AgentEvent.TurnComplete ignored -> {
                        if (!response.isEmpty() && response.charAt(response.length() - 1) != '\n') response.append('\n');
                    }
                    case AgentEvent.UsageEvent usage -> {
                        input = usage.inputTokens();
                        output = usage.outputTokens();
                    }
                    case AgentEvent.ErrorEvent error -> {
                        failure = safeTerminalText(error.message());
                        exit = 1;
                    }
                    case AgentEvent.PermissionRequestEvent request -> request.future().complete(PermissionResponse.DENY);
                    case AgentEvent.AskUserRequestEvent request -> request.future().complete(Map.of("_declined", "true"));
                    default -> {}
                }
                if (event instanceof AgentEvent.LoopComplete complete) {
                    if (complete.totalTurns() == 0 && exit == 0) {
                        failure = "Agent did not finish";
                        exit = 1;
                    }
                    break;
                }
            }
        } finally {
            EventQueue.cancel(queue);
        }
        if (options.json()) {
            out.println(JSON.writeValueAsString(new Result(session, response.toString(), input, output, failure)));
        } else {
            if (!response.isEmpty()) out.println(response.toString().stripTrailing());
            if (failure != null) err.println(failure);
            err.println("Session " + session);
        }
        return exit;
    }

    private static String safeTerminalText(String text) {
        if (text == null) return "";
        var safe = new StringBuilder(text.length());
        text.codePoints().filter(c -> c == '\n' || c == '\t' || !Character.isISOControl(c))
                .forEach(safe::appendCodePoint);
        return safe.toString();
    }

    private static Options parse(String[] args) {
        String command = "interactive";
        String config = System.getenv("SAMAEL_CODE_CONFIG");
        if (config == null || config.isBlank()) config = System.getenv("SLATE_RELAY_CONFIG");
        if (config == null || config.isBlank()) config = System.getenv("MEWCODE_CONFIG");
        String provider = null;
        String resume = null;
        boolean edits = false, json = false, probe = false;
        int timeout = 180;
        var prompt = new ArrayList<String>();

        int start = 0;
        if (args.length > 0 && List.of("doctor", "exec").contains(args[0])) {
            command = args[0];
            start = 1;
        }
        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--help", "-h" -> { return new Options("help", null, null, null, false, false, false, 0, ""); }
                case "--version", "-V" -> { return new Options("version", null, null, null, false, false, false, 0, ""); }
                case "--config" -> config = value(args, ++i, arg);
                case "--provider" -> provider = value(args, ++i, arg);
                case "--resume" -> resume = value(args, ++i, arg);
                case "--allow-edits" -> edits = true;
                case "--json" -> json = true;
                case "--probe" -> probe = true;
                case "--timeout" -> {
                    try {
                        timeout = Integer.parseInt(value(args, ++i, arg));
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("--timeout requires an integer between 1 and 3600");
                    }
                    if (timeout < 1 || timeout > 3600) throw new IllegalArgumentException("--timeout must be between 1 and 3600");
                }
                case "--" -> {
                    prompt.addAll(Arrays.asList(args).subList(i + 1, args.length));
                    i = args.length;
                }
                default -> {
                    if (arg.startsWith("-")) throw new IllegalArgumentException("Unknown option: " + arg);
                    if ("exec".equals(command)) prompt.add(arg);
                    else if (start == 0 && args.length == 1) config = arg;
                    else throw new IllegalArgumentException("Unexpected argument: " + arg);
                }
            }
        }
        if (probe && !"doctor".equals(command)) throw new IllegalArgumentException("--probe requires doctor");
        if (!"exec".equals(command) && (resume != null || edits || json || timeout != 180 || !prompt.isEmpty())) {
            throw new IllegalArgumentException("Task options require exec");
        }
        String task = String.join(" ", prompt).strip();
        if ("exec".equals(command) && task.isBlank()) throw new IllegalArgumentException("exec needs a prompt");
        return new Options(command, config, provider, resume, edits, json, probe, timeout, task);
    }

    private static String value(String[] args, int index, String flag) {
        if (index >= args.length || args[index].isBlank() || args[index].startsWith("--")) {
            throw new IllegalArgumentException(flag + " needs a value");
        }
        return args[index];
    }
}
