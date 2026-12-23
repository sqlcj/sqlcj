package org.sqlcj.compiler;

import java.nio.file.Path;

/**
 * One file of the output directory that the next generation would write or
 * delete, at its path resolved against that directory.
 */
public record StaleFile(Change change, Path path) {

    /** What the next generation would do with a file. */
    public enum Change {
        ADDED,
        CHANGED,
        REMOVED
    }
}
