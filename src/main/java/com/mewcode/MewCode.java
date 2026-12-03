// 来源：公众号@小林coding
// 后端八股网站：xiaolincoding.com
// Agent网站：xiaolinnote.com
// 简历模版：jianli.xiaolinnote.com


package com.mewcode;

import com.mewcode.config.AppConfig;
import com.mewcode.tui.MewCodeModel;

import com.williamcallahan.tui4j.compat.bubbletea.Program;

import java.util.List;
import sun.misc.Signal;

public class MewCode {

    public static final String NAME = "Samael Code";
    public static final String COMMAND = "samael-code";
    public static final String VERSION = "0.2.0";

    public static void main(String[] args) {
        int status = Cli.run(args, System.out, System.err);
        if (status != 0) System.exit(status);
    }

    static void runInteractive(AppConfig config, com.mewcode.config.ProviderConfig selected) {
        var model = new MewCodeModel(
                selected == null ? config.getProviders() : List.of(selected),
                config.getMcpServers() != null ? config.getMcpServers() : List.of(),
                config.getHooks() != null ? config.getHooks() : List.of(),
                com.mewcode.permission.PermissionMode.fromConfig(config.getPermissionMode())
        );

        var program = new Program(model);

        model.setProgram(program);

        System.out.print("\033[?25l");

        // Re-register SIGINT handler after TUI4J's program.run() starts,
        // overriding the framework's default quit-on-SIGINT behavior.
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            try {
                Signal.handle(new Signal("INT"), sig -> model.handleSigint());
            } catch (IllegalArgumentException ignored) {}
        });

        try {
            program.run();
        } finally {
            model.shutdown();
            System.out.print("\033[?25h");
            System.out.flush();
        }
    }
}

