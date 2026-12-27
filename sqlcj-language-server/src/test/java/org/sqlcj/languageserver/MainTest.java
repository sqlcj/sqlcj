package org.sqlcj.languageserver;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.YamlConfigLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The server as a process of its own, as an editor starts it. */
class MainTest {

    private static final String INITIALIZE = """
        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""";

    private static final String SHUTDOWN = """
        {"jsonrpc":"2.0","id":2,"method":"shutdown"}""";

    private static final String EXIT = """
        {"jsonrpc":"2.0","method":"exit"}""";

    @TempDir
    Path tempDir;

    @Test
    void shouldWriteOnlyMessagesAndEndWithZeroAfterShutdown() throws Exception {
        Path queries = Files.writeString(tempDir.resolve("queries.sql"), "");

        Files.writeString(tempDir.resolve("schema.sql"), "CREATE TABLE users (id bigint PRIMARY KEY);\n");
        Files.writeString(tempDir.resolve("sqlcj.yaml"), """
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        String open = """
            {"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"%s",\
            "languageId":"sql","version":1,"text":"-- name: GetUser :one\\nSELECT nickname FROM users;"}}}"""
            .formatted(queries.toUri());

        Process process = start();

        try {
            InputStream output = process.getInputStream();

            send(process, INITIALIZE);
            assertEquals(1, receive(output).get("id").getAsInt());

            send(process, open);
            assertEquals(
                "textDocument/publishDiagnostics",
                receive(output).get("method").getAsString()
            );

            send(process, SHUTDOWN);
            assertEquals(2, receive(output).get("id").getAsInt());

            send(process, EXIT);
            assertNull(receive(output));
            assertEnds(0, process);
        } finally {
            process.destroyForcibly();
        }
    }

    /** An editor may run the server on a Java that has no compiler to read a repository with. */
    @Test
    void shouldAnswerADefinitionWithNothingOnAJavaWithoutItsCompiler() throws Exception {
        Path queries = Files.writeString(
            tempDir.resolve("queries.sql"),
            "-- name: GetUser :one\nSELECT id FROM users;\n"
        );
        Path configFile = Files.writeString(tempDir.resolve("sqlcj.yaml"), """
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        Files.writeString(tempDir.resolve("schema.sql"), "CREATE TABLE users (id bigint PRIMARY KEY);\n");
        new SqlcjCompiler().compile(new YamlConfigLoader().load(configFile), configFile);

        String open = """
            {"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"%s",\
            "languageId":"sql","version":1,"text":"-- name: GetUser :one\\nSELECT nickname FROM users;"}}}"""
            .formatted(queries.toUri());
        String definition = """
            {"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"%s"},\
            "position":{"line":0,"character":10}}}"""
            .formatted(queries.toUri());

        // The modules of Java SE do not include jdk.compiler.
        Process process = start("--limit-modules", "java.se");

        try {
            InputStream output = process.getInputStream();

            send(process, INITIALIZE);
            assertEquals(1, receive(output).get("id").getAsInt());

            send(process, open);
            assertEquals(
                "textDocument/publishDiagnostics",
                receive(output).get("method").getAsString()
            );

            send(process, definition);
            assertEquals("[]", receive(output).get("result").toString());
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void shouldEndWithOneOnExitWithoutShutdown() throws Exception {
        Process process = start();

        try {
            send(process, EXIT);
            assertEnds(1, process);
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void shouldEndWithOneWhenItsInputEnds() throws Exception {
        Process process = start();

        try {
            send(process, INITIALIZE);
            assertEquals(1, receive(process.getInputStream()).get("id").getAsInt());

            process.getOutputStream().close();
            assertNull(receive(process.getInputStream()));
            assertEnds(1, process);
        } finally {
            process.destroyForcibly();
        }
    }

    private Process start(String... javaOptions) throws IOException {
        List<String> command = new ArrayList<>();

        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(javaOptions));
        command.addAll(
            List.of(
                "-cp",
                System.getProperty("java.class.path"),
                "org.sqlcj.languageserver.Main",
                "--stdio"
            )
        );

        return new ProcessBuilder(command)
            .directory(tempDir.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    }

    private static void assertEnds(int exitCode, Process process) throws InterruptedException {
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the server is still running");
        assertEquals(exitCode, process.exitValue());
    }

    private static void send(Process process, String message) throws IOException {
        byte[] content = message.getBytes(StandardCharsets.UTF_8);
        OutputStream input = process.getOutputStream();

        input.write("Content-Length: %d\r\n\r\n".formatted(content.length).getBytes(StandardCharsets.US_ASCII));
        input.write(content);
        input.flush();
    }

    /** The next message, whose frame must begin at the very next byte, or {@code null} at the end. */
    private static JsonObject receive(InputStream output) throws IOException {
        StringBuilder header = new StringBuilder();

        while (header.indexOf("\r\n\r\n") < 0) {
            int next = output.read();

            if (next < 0) {
                assertEquals("", header.toString());

                return null;
            }

            header.append((char) next);
        }

        assertTrue(header.toString().matches("Content-Length: \\d+\r\n\r\n"), header::toString);

        int length = Integer.parseInt(header.substring("Content-Length: ".length()).trim());

        return JsonParser.parseString(new String(output.readNBytes(length), StandardCharsets.UTF_8))
            .getAsJsonObject();
    }
}
