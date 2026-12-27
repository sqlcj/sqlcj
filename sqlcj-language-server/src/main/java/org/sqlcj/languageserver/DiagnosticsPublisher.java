package org.sqlcj.languageserver;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.services.LanguageClient;

import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Holds the open documents and publishes the diagnostics of the configurations
 * they lead to, a short while after the last event.
 */
final class DiagnosticsPublisher {

    private static final long DELAY_MILLIS = 300;

    /** An open document, by the URI the client gave it. */
    record Document(String uri, String text) {
    }

    /** Runs every pass, and lets the process end while one runs. */
    private final ScheduledExecutorService passes = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "sqlcj-analysis");

        thread.setDaemon(true);

        return thread;
    });

    private final DiagnosticsAnalysis analysis = new DiagnosticsAnalysis();

    private LanguageClient client;

    /** The open documents in the order they were opened, guarded by this object. */
    private final Map<Path, Document> documents = new LinkedHashMap<>();

    /** The number of events so far, guarded by this object. */
    private long events;

    /** The pass the last event scheduled, guarded by this object. */
    private Future<?> scheduled;

    /**
     * Guards what is sent. It is not the lock of the events, so a client that
     * is slow to read cannot keep the server from reading.
     */
    private final Object output = new Object();

    /** The URI each file with diagnostics was published under, guarded by {@link #output}. */
    private Map<Path, String> published = Map.of();

    /** Whether the client asked for the end, guarded by {@link #output}. */
    private boolean stopped;

    void connect(LanguageClient client) {
        this.client = client;
    }

    /** A document was opened with a text, or its text was replaced. */
    synchronized void changed(String uri, String text) {
        path(uri).ifPresent(path -> {
            documents.put(path, new Document(uri, text));
            schedule();
        });
    }

    synchronized void closed(String uri) {
        path(uri).ifPresent(path -> {
            documents.remove(path);
            schedule();
        });
    }

    /** The open documents as they are now, which later events do not change. */
    synchronized Map<Path, Document> open() {
        return new LinkedHashMap<>(documents);
    }

    /** The text of each of the given documents. */
    static Map<Path, String> texts(Map<Path, Document> open) {
        Map<Path, String> texts = new LinkedHashMap<>();

        open.forEach((path, document) -> texts.put(path, document.text()));

        return texts;
    }

    /** Files on disk may have changed. */
    synchronized void filesChanged() {
        schedule();
    }

    /** Publishes nothing from here on, and returns once nothing is being sent. */
    void stop() {
        synchronized (output) {
            stopped = true;
        }
    }

    private void schedule() {
        events++;

        if (scheduled != null) {
            scheduled.cancel(false);
        }

        scheduled = passes.schedule(this::pass, DELAY_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void pass() {
        Map<Path, Document> open;
        long seen;

        synchronized (this) {
            open = open();
            seen = events;
        }

        Map<Path, Set<Diagnostic>> found = analysis.run(texts(open));

        synchronized (this) {
            if (events != seen) {
                return;
            }
        }

        publish(found, open);
    }

    private void publish(Map<Path, Set<Diagnostic>> found, Map<Path, Document> open) {
        Map<Path, String> uris = new HashMap<>();

        for (Path path : found.keySet()) {
            Document document = open.get(path);

            uris.put(path, document == null ? path.toUri().toString() : document.uri());
        }

        synchronized (output) {
            if (stopped) {
                return;
            }

            // A client may take two spellings of one file for the same document, so
            // the former one is emptied before the file is published under the other.
            published.forEach((path, uri) -> {
                if (uris.containsKey(path) && !uris.get(path).equals(uri)) {
                    send(uri, List.of());
                }
            });

            found.forEach((path, diagnostics) -> send(uris.get(path), List.copyOf(diagnostics)));

            published.forEach((path, uri) -> {
                if (!uris.containsKey(path)) {
                    send(uri, List.of());
                }
            });

            published = uris;
        }
    }

    private void send(String uri, List<Diagnostic> diagnostics) {
        client.publishDiagnostics(new PublishDiagnosticsParams(uri, diagnostics));
    }

    /** The file a URI names, or nothing when it names none on this machine. */
    static Optional<Path> path(String text) {
        try {
            URI uri = URI.create(text);

            return "file".equalsIgnoreCase(uri.getScheme())
                ? Optional.of(Path.of(uri).toAbsolutePath().normalize())
                : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
