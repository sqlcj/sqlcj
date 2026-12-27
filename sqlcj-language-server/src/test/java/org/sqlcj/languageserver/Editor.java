package org.sqlcj.languageserver;

import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensCapabilities;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesCapabilities;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.RegistrationParams;
import org.eclipse.lsp4j.ShowDocumentParams;
import org.eclipse.lsp4j.ShowDocumentResult;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentClientCapabilities;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceClientCapabilities;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** An editor connected to a server of this process by the server's two streams. */
final class Editor implements AutoCloseable {

    /** Long enough for the first analysis of a process on a busy machine. */
    private static final long TIMEOUT_SECONDS = 30;

    private final BlockingQueue<PublishDiagnosticsParams> received = new LinkedBlockingQueue<>();

    final BlockingQueue<RegistrationParams> registrations = new LinkedBlockingQueue<>();

    /** What the server asked to show, all of it before the answer to the command that led to it. */
    final BlockingQueue<ShowDocumentParams> shown = new LinkedBlockingQueue<>();

    final BlockingQueue<MessageParams> messages = new LinkedBlockingQueue<>();

    private final PipedOutputStream toServer = new PipedOutputStream();
    private final PipedOutputStream toEditor = new PipedOutputStream();
    private final LanguageServer server;

    final InitializeResult initialized;

    private Editor(ClientCapabilities capabilities) throws Exception {
        SqlcjLanguageServer started = new SqlcjLanguageServer();
        Launcher<LanguageClient> serverSide = LSPLauncher.createServerLauncher(
            started,
            new PipedInputStream(toServer),
            toEditor
        );

        started.connect(serverSide.getRemoteProxy());
        serverSide.startListening();

        Launcher<LanguageServer> editorSide = LSPLauncher.createClientLauncher(
            new Client(),
            new PipedInputStream(toEditor),
            toServer
        );

        editorSide.startListening();
        server = editorSide.getRemoteProxy();

        InitializeParams params = new InitializeParams();

        params.setCapabilities(capabilities);

        initialized = server.initialize(params).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        server.initialized(new InitializedParams());
    }

    static Editor start() throws Exception {
        return new Editor(new ClientCapabilities());
    }

    static Editor startRegisteringWatchers() throws Exception {
        WorkspaceClientCapabilities workspace = new WorkspaceClientCapabilities();

        workspace.setDidChangeWatchedFiles(new DidChangeWatchedFilesCapabilities(true));

        return new Editor(new ClientCapabilities(workspace, null, null));
    }

    static Editor startRegisteringLinks() throws Exception {
        TextDocumentClientCapabilities textDocument = new TextDocumentClientCapabilities();

        textDocument.setCodeLens(new CodeLensCapabilities(true));

        return new Editor(new ClientCapabilities(null, textDocument, null));
    }

    void open(String uri, String text) {
        server.getTextDocumentService()
            .didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "sql", 1, text)));
    }

    void change(String uri, String text) {
        server.getTextDocumentService()
            .didChange(
                new DidChangeTextDocumentParams(
                    new VersionedTextDocumentIdentifier(uri, 2),
                    List.of(new TextDocumentContentChangeEvent(text))
                )
            );
    }

    void close(String uri) {
        server.getTextDocumentService()
            .didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
    }

    void filesChanged() {
        server.getWorkspaceService().didChangeWatchedFiles(new DidChangeWatchedFilesParams(List.of()));
    }

    List<? extends Location> definition(String uri, int line, int character) throws Exception {
        return server.getTextDocumentService()
            .definition(new DefinitionParams(new TextDocumentIdentifier(uri), new Position(line, character)))
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .getLeft();
    }

    List<? extends CodeLens> links(String uri) throws Exception {
        return server.getTextDocumentService()
            .codeLens(new CodeLensParams(new TextDocumentIdentifier(uri)))
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    void click(CodeLens link) throws Exception {
        Command command = link.getCommand();

        server.getWorkspaceService()
            .executeCommand(new ExecuteCommandParams(command.getCommand(), command.getArguments()))
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** The next message, which must be about the given file. */
    List<Diagnostic> next(String uri) throws InterruptedException {
        PublishDiagnosticsParams params = received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertNotNull(params, "nothing was published");
        assertEquals(uri, params.getUri());

        return params.getDiagnostics();
    }

    /** The next messages about as many files, in any order. */
    Map<String, List<Diagnostic>> nextOfFiles(int files) throws InterruptedException {
        Map<String, List<Diagnostic>> diagnostics = new LinkedHashMap<>();

        for (int file = 0; file < files; file++) {
            PublishDiagnosticsParams params = received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertNotNull(params, "nothing was published");
            diagnostics.put(params.getUri(), params.getDiagnostics());
        }

        return diagnostics;
    }

    /** Ends the server, and proves that it sent nothing the test did not name. */
    @Override
    public void close() throws IOException {
        server.shutdown().orTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
        toServer.close();
        toEditor.close();

        assertEquals(List.of(), List.copyOf(received));
    }

    private final class Client implements LanguageClient {

        @Override
        public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
            received.add(diagnostics);
        }

        @Override
        public CompletableFuture<Void> registerCapability(RegistrationParams params) {
            registrations.add(params);

            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void telemetryEvent(Object object) {
        }

        @Override
        public void showMessage(MessageParams params) {
            messages.add(params);
        }

        /** Never answers, because the server must not wait for the answer. */
        @Override
        public CompletableFuture<ShowDocumentResult> showDocument(ShowDocumentParams params) {
            shown.add(params);

            return new CompletableFuture<>();
        }

        @Override
        public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams params) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void logMessage(MessageParams message) {
        }
    }
}
