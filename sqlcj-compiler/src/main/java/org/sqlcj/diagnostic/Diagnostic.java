package org.sqlcj.diagnostic;

import java.nio.file.Path;

/**
 * One diagnostic of a run.
 *
 * @param file    the source file the diagnostic is about, or {@code null} when
 *                none is known
 * @param line    the one-based line the diagnostic's text names, which is the
 *                header line for a rejected query, or {@code 0} for none
 * @param range   the exact text of the file the diagnostic is about, or
 *                {@code null} when it is not known
 * @param message the diagnostic without its location
 */
public record Diagnostic(Path file, int line, SourceRange range, String message) {

    public Diagnostic {
        message = MessageText.oneLine(message);
    }

    /**
     * The diagnostic as a run prints it. One of a source line begins with the
     * path of the source and the line, the form IDE terminals and CI log
     * viewers turn into a link to the file.
     */
    public String text() {
        return line > 0
            ? "%s:%d: %s".formatted(file, line, message)
            : message;
    }
}
