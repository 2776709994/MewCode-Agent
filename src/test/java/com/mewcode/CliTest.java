package com.mewcode;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mewcode.session.SessionManager;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class CliTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void helpAndInvalidArgumentsWorkWithoutConfiguration(@TempDir Path workspace) {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        assertEquals(0, Cli.run(new String[]{"--help"}, new PrintStream(output), new PrintStream(errors), workspace));
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("doctor"));
        assertEquals(2, Cli.run(new String[]{"exec", "--timeout", "zero"}, new PrintStream(output),
                new PrintStream(errors), workspace));
    }

    @Test
    void execRunsToolsAndReturnsStructuredResults(@TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("probe.txt"), "local fixture");
        var requests = new CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.add(JSON.readTree(exchange.getRequestBody()));
            String chunk = requests.size() == 1 ? """
                    {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_probe","function":{"name":"ReadFile","arguments":"{\\"file_path\\":\\"probe.txt\\"}"}}]},"finish_reason":"tool_calls"}]}
                    """ : """
                    {"choices":[{"delta":{"content":"fixture read"},"finish_reason":"stop"}],"usage":{"prompt_tokens":42,"completion_tokens":7}}
                    """;
            byte[] wire = ("data: " + chunk.strip() + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, wire.length);
            try (var body = exchange.getResponseBody()) { body.write(wire); }
        });
        server.start();
        try {
            Path config = workspace.resolve("fixture-config.yaml");
            Path key = workspace.resolve("fixture.key");
            Files.writeString(key, "test-key");
            Files.writeString(config, """
                    providers:
                      - name: Fixture
                        protocol: openai-compat
                        base_url: http://127.0.0.1:%d
                        model: test
                        api_key_file: '%s'
                    """.formatted(server.getAddress().getPort(), key.toString().replace("'", "''")));
            var output = new ByteArrayOutputStream();
            var errors = new ByteArrayOutputStream();
            int status = Cli.run(new String[]{"exec", "--config", config.toString(), "--provider", "Fixture",
                    "--json", "--", "read the fixture"}, new PrintStream(output), new PrintStream(errors), workspace);
            assertEquals(0, status, errors.toString(StandardCharsets.UTF_8));
            var result = JSON.readValue(output.toByteArray(), Cli.Result.class);
            assertEquals("fixture read", result.output());
            assertEquals(42, result.inputTokens());
            assertEquals(2, requests.size());
            List<String> names = new java.util.ArrayList<>();
            requests.getFirst().path("tools").forEach(node -> names.add(node.path("function").path("name").asText()));
            assertTrue(names.contains("ReadFile"));
            assertFalse(names.contains("WriteFile"));
            assertFalse(names.contains("Bash"));
            assertTrue(requests.getLast().path("messages").get(3).path("content").asText().contains("local fixture"));
            assertFalse(SessionManager.loadSession(workspace.toString(), result.sessionId()).isEmpty());
        } finally {
            server.stop(0);
        }
    }
}
