// 来源：公众号@小林coding
// 后端八股网站：xiaolincoding.com
// Agent网站：xiaolinnote.com
// 简历模版：jianli.xiaolinnote.com

package com.mewcode.prompt;

import com.mewcode.ProcessExecution;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Assembles a system prompt from prioritized sections.
 */
public class PromptBuilder {

    // ── Inner types ─────────────────────────────────────────────────────

    public record Section(String name, int priority, String content) {}

    public record EnvironmentContext(
            String workDir,
            String os,
            String arch,
            String shell,
            boolean isGitRepo,
            String gitBranch,
            String model,
            String date) {}

    public record BuildOptions(
            String skillSection) {}

    // ── Builder state ───────────────────────────────────────────────────

    private final List<Section> sections = new ArrayList<>();

    public PromptBuilder add(Section section) {
        sections.add(section);
        return this;
    }

    public String build() {
        sections.sort(Comparator.comparingInt(Section::priority));

        var parts = new ArrayList<String>();
        for (Section s : sections) {
            String content = s.content() == null ? "" : s.content().strip();
            if (!content.isEmpty()) {
                parts.add(content);
            }
        }
        return String.join("\n\n", parts);
    }

    // ── Static convenience methods ──────────────────────────────────────

    /** Detect the current runtime environment. */
    public static EnvironmentContext detectEnvironment(String model) {
        return detectEnvironment(model, Path.of(System.getProperty("user.dir")));
    }

    public static EnvironmentContext detectEnvironment(String model, Path root) {
        String workDir = root.toAbsolutePath().normalize().toString();
        String osName = System.getProperty("os.name", "unknown").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "unknown");
        String shell = System.getenv("SHELL");
        if (shell == null || shell.isEmpty()) shell = "bash";
        boolean isGitRepo = "true".equals(git(workDir, "--is-inside-work-tree"));
        String gitBranch = isGitRepo ? git(workDir, "--abbrev-ref", "HEAD") : "";
        return new EnvironmentContext(workDir, osName, arch, shell, isGitRepo, gitBranch, model, LocalDate.now().toString());
    }

    private static String git(String root, String... args) {
        var command = new ArrayList<>(List.of("git", "-C", root, "rev-parse"));
        command.addAll(List.of(args));
        try {
            var result = ProcessExecution.capture(new ProcessBuilder(command), Duration.ofSeconds(3));
            return result.exitCode() == 0 ? result.output().strip() : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (IOException e) {
            return "";
        }
    }

    /** Build a complete system prompt from the environment and options. */
    public static String buildSystemPrompt(EnvironmentContext env, BuildOptions options) {
        var builder = new PromptBuilder();

        builder.add(PromptSections.identitySection());
        builder.add(PromptSections.systemSection());
        builder.add(PromptSections.doingTasksSection());
        builder.add(PromptSections.executingActionsSection());
        builder.add(PromptSections.usingToolsSection());
        builder.add(PromptSections.toneStyleSection());
        builder.add(PromptSections.outputEfficiencySection());
        builder.add(PromptSections.environmentSection(env));

        if (options.skillSection() != null && !options.skillSection().isEmpty()) {
            builder.add(new Section("Skills", 90, options.skillSection()));
        }

        return builder.build();
    }
}
