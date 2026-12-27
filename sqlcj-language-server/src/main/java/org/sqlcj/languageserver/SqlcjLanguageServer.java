package org.sqlcj.languageserver;

import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensCapabilities;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.CodeLensRegistrationOptions;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesCapabilities;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentFilter;
import org.eclipse.lsp4j.ExecuteCommandOptions;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.FileSystemWatcher;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.RegistrationParams;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.TextDocumentClientCapabilities;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.TextDocumentSyncOptions;
import org.eclipse.lsp4j.WorkspaceClientCapabilities;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/** The protocol's side of the server, which turns the editor's messages into events. */
final class SqlcjLanguageServer implements LanguageServer {

    private static final String WATCHED_FILES = "workspace/didChangeWatchedFiles";
    private static final String CODE_LENS = "textDocument/codeLens";

    private final DiagnosticsPublisher publisher = new DiagnosticsPublisher();
    private final Navigation navigation = new Navigation();

    private LanguageClient client;
    private boolean registersWatchers;
    private boolean registersLinks;
    private volatile boolean shutDown;

    /** Names the client before it sends its first message. */
    void connect(LanguageClient client) {
        this.client = client;

        publisher.connect(client);
        navigation.connect(client);
    }

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        registersWatchers = Optional.ofNullable(params.getCapabilities())
            .map(capabilities -> capabilities.getWorkspace())
            .map(WorkspaceClientCapabilities::getDidChangeWatchedFiles)
            .map(DidChangeWatchedFilesCapabilities::getDynamicRegistration)
            .orElse(false);
        registersLinks = Optional.ofNullable(params.getCapabilities())
            .map(capabilities -> capabilities.getTextDocument())
            .map(TextDocumentClientCapabilities::getCodeLens)
            .map(CodeLensCapabilities::getDynamicRegistration)
            .orElse(false);

        TextDocumentSyncOptions sync = new TextDocumentSyncOptions();

        sync.setOpenClose(true);
        sync.setChange(TextDocumentSyncKind.Full);
        sync.setSave(true);

        ServerCapabilities capabilities = new ServerCapabilities();

        capabilities.setTextDocumentSync(sync);
        capabilities.setDefinitionProvider(true);
        capabilities.setExecuteCommandProvider(new ExecuteCommandOptions(List.of(Navigation.OPEN_QUERY)));

        return CompletableFuture.completedFuture(new InitializeResult(capabilities));
    }

    @Override
    public void initialized(InitializedParams params) {
        List<Registration> registrations = new ArrayList<>();

        if (registersWatchers) {
            registrations.add(watchedFiles());
        }

        if (registersLinks) {
            registrations.add(links());
        }

        if (!registrations.isEmpty()) {
            client.registerCapability(new RegistrationParams(registrations));
        }
    }

    private static Registration watchedFiles() {
        List<FileSystemWatcher> watchers = Stream.of("**/*.sql", "**/sqlcj.{yaml,yml}")
            .map(pattern -> new FileSystemWatcher(Either.forLeft(pattern)))
            .toList();

        return new Registration(
            WATCHED_FILES,
            WATCHED_FILES,
            new DidChangeWatchedFilesRegistrationOptions(watchers)
        );
    }

    /**
     * Asks for the links of the files that can be generated repositories, which
     * the client does not send, because they are no SQL documents.
     */
    private static Registration links() {
        DocumentFilter repositories = new DocumentFilter();

        repositories.setScheme("file");
        repositories.setPattern("**/repositories/*Repository.java");

        CodeLensRegistrationOptions options = new CodeLensRegistrationOptions();

        options.setDocumentSelector(List.of(repositories));

        return new Registration(CODE_LENS, CODE_LENS, options);
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        shutDown = true;
        publisher.stop();

        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void exit() {
        System.exit(shutDown ? 0 : 1);
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return new TextDocumentService() {

            @Override
            public void didOpen(DidOpenTextDocumentParams params) {
                TextDocumentItem document = params.getTextDocument();

                publisher.changed(document.getUri(), document.getText());
            }

            @Override
            public void didChange(DidChangeTextDocumentParams params) {
                for (TextDocumentContentChangeEvent change : params.getContentChanges()) {
                    publisher.changed(params.getTextDocument().getUri(), change.getText());
                }
            }

            @Override
            public void didSave(DidSaveTextDocumentParams params) {
                publisher.filesChanged();
            }

            @Override
            public void didClose(DidCloseTextDocumentParams params) {
                publisher.closed(params.getTextDocument().getUri());
            }

            @Override
            public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
                DefinitionParams params
            ) {
                return navigation.methods(
                    publisher.open(),
                    params.getTextDocument().getUri(),
                    params.getPosition()
                );
            }

            @Override
            public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
                return navigation.links(params.getTextDocument().getUri());
            }
        };
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return new WorkspaceService() {

            @Override
            public void didChangeConfiguration(DidChangeConfigurationParams params) {
                // The server has no settings.
            }

            @Override
            public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
                publisher.filesChanged();
            }

            @Override
            public CompletableFuture<Object> executeCommand(ExecuteCommandParams params) {
                return navigation.openQuery(publisher.open(), params.getArguments());
            }
        };
    }
}
