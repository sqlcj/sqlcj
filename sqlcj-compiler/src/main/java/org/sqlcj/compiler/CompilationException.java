package org.sqlcj.compiler;

import org.sqlcj.diagnostic.Diagnostic;

import java.util.List;

/**
 * Signals that configured SQL sources cannot be loaded or compiled, that their
 * generated output cannot be written, or that they are not verified against a
 * database.
 *
 * <p>A run reports every rejected query at once, so the failure carries an
 * ordered list of diagnostics rather than one message. Every other failure
 * carries the single diagnostic that ended the run.
 */
public class CompilationException extends RuntimeException {

    private final List<Diagnostic> details;

    public CompilationException(String message) {
        this(null, unlocated(List.of(message)));
    }

    public CompilationException(String message, Throwable cause) {
        this(cause, unlocated(List.of(message)));
    }

    public CompilationException(List<String> diagnostics) {
        this(null, unlocated(diagnostics));
    }

    private CompilationException(Throwable cause, List<Diagnostic> details) {
        super(String.join(System.lineSeparator(), texts(details)), cause);

        this.details = List.copyOf(details);
    }

    /** The failure of a run that ends with {@code details}, in their order. */
    public static CompilationException of(List<Diagnostic> details) {
        return new CompilationException(null, details);
    }

    /** The failure of a run that one diagnostic ended. */
    static CompilationException of(Diagnostic detail, Throwable cause) {
        return new CompilationException(cause, List.of(detail));
    }

    /** The diagnostics of the failure as data, in the order they are reported. */
    public List<Diagnostic> details() {
        return details;
    }

    /** The text of each diagnostic, in the order they are reported. */
    public List<String> diagnostics() {
        return texts(details);
    }

    private static List<String> texts(List<Diagnostic> details) {
        return details.stream()
            .map(Diagnostic::text)
            .toList();
    }

    private static List<Diagnostic> unlocated(List<String> diagnostics) {
        return diagnostics.stream()
            .map(message -> new Diagnostic(null, 0, null, message))
            .toList();
    }
}
