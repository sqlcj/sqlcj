package org.sqlcj.languageserver;

import com.google.gson.JsonElement;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ShowDocumentParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.sqlcj.compiler.QueryMethod;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.io.GeneratedOutputManifest;
import org.sqlcj.languageserver.DiagnosticsPublisher.Document;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Leads from the name of a query to its generated method and back. Every
 * request runs on a thread of its own, so none waits for an analysis, and one
 * that is cancelled before it starts never runs.
 */
final class Navigation {

    /** The command of a link, which takes the repository's URI and the method's name. */
    static final String OPEN_QUERY = "sqlcj.openQuery";

    private final ExecutorService requests = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "sqlcj-navigation");

        thread.setDaemon(true);

        return thread;
    });

    private final Configurations configurations = new Configurations();
    private final SqlcjCompiler compiler = new SqlcjCompiler();
    private final GeneratedOutputManifest manifest = new GeneratedOutputManifest();
    private final RepositoryMethods repositoryMethods = new RepositoryMethods();

    private LanguageClient client;

    void connect(LanguageClient client) {
        this.client = client;
    }

    /**
     * The generated methods of the query whose name is at a position, one for
     * each configuration entry that names the file, and none elsewhere.
     *
     * @param open the open documents at the time of the request
     */
    CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> methods(
        Map<Path, Document> open,
        String uri,
        Position position
    ) {
        return CompletableFuture.supplyAsync(
            () -> Either.forLeft(
                DiagnosticsPublisher.path(uri)
                    .map(file -> methods(DiagnosticsPublisher.texts(open), file, position))
                    .orElse(List.of())
            ),
            requests
        );
    }

    private List<Location> methods(Map<Path, String> texts, Path file, Position position) {
        List<Location> locations = new ArrayList<>();

        for (Path configFile : Configurations.nearest(texts.keySet())) {
            for (QueryMethod query : queryMethods(() -> configurations.loadNearest(configFile), texts)) {
                if (!query.queriesPath().equals(file) || !contains(nameRange(query), position)) {
                    continue;
                }

                Range method = repositoryMethods.read(query.repositoryPath()).get(query.method());

                if (method != null) {
                    locations.add(new Location(query.repositoryPath().toUri().toString(), method));
                }
            }
        }

        return locations;
    }

    /** A link above each method of a generated repository, and none in any other file. */
    CompletableFuture<List<? extends CodeLens>> links(String uri) {
        return CompletableFuture.supplyAsync(
            () -> DiagnosticsPublisher.path(uri)
                .filter(repository -> manifest.owner(repository).isPresent())
                .map(repository -> links(uri, repository))
                .orElse(List.of()),
            requests
        );
    }

    private List<CodeLens> links(String uri, Path repository) {
        List<CodeLens> links = new ArrayList<>();

        repositoryMethods.read(repository)
            .forEach(
                (method, range) -> links.add(
                    new CodeLens(range, new Command("Go to SQL Query", OPEN_QUERY, List.of(uri, method)), null)
                )
            );

        return links;
    }

    /**
     * Asks the client to show the query of a link, or tells the user that there
     * is none. The client's answer is not waited for.
     *
     * @param open the open documents at the time of the request
     * @param arguments the arguments of the link's command
     */
    CompletableFuture<Object> openQuery(Map<Path, Document> open, List<Object> arguments) {
        return CompletableFuture.supplyAsync(() -> {
            String uri = ((JsonElement) arguments.get(0)).getAsString();
            String method = ((JsonElement) arguments.get(1)).getAsString();

            DiagnosticsPublisher.path(uri)
                .flatMap(repository -> query(DiagnosticsPublisher.texts(open), repository, method))
                .ifPresentOrElse(query -> show(open, query), () -> reportMissingQuery(method));

            return null;
        }, requests);
    }

    private Optional<QueryMethod> query(Map<Path, String> texts, Path repository, String method) {
        return manifest.owner(repository)
            .flatMap(
                configFile -> queryMethods(() -> configurations.load(configFile), texts).stream()
                    .filter(query -> query.repositoryPath().equals(repository))
                    .filter(query -> query.method().equals(method))
                    .findFirst()
            );
    }

    private void show(Map<Path, Document> open, QueryMethod query) {
        Document document = open.get(query.queriesPath());

        ShowDocumentParams params = new ShowDocumentParams(
            document == null ? query.queriesPath().toUri().toString() : document.uri()
        );

        params.setTakeFocus(true);
        params.setSelection(nameRange(query));

        client.showDocument(params);
    }

    private void reportMissingQuery(String method) {
        client.showMessage(
            new MessageParams(
                MessageType.Warning,
                "No SQL query found for the method '%s'; generate again or correct the configuration"
                    .formatted(method)
            )
        );
    }

    /** The queries of a configuration, and none when it cannot be loaded, which its diagnostics say. */
    private List<QueryMethod> queryMethods(Supplier<Config> configuration, Map<Path, String> texts) {
        Config config;

        try {
            config = configuration.get();
        } catch (RuntimeException e) {
            return List.of();
        }

        return compiler.queryMethods(config, texts);
    }

    private static Range nameRange(QueryMethod query) {
        return DiagnosticsAnalysis.range(query.name());
    }

    /** Whether a position is in a range of one line, its end included. */
    private static boolean contains(Range range, Position position) {
        return position.getLine() == range.getStart().getLine()
            && position.getCharacter() >= range.getStart().getCharacter()
            && position.getCharacter() <= range.getEnd().getCharacter();
    }
}
