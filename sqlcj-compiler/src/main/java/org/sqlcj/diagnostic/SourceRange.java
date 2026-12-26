package org.sqlcj.diagnostic;

/**
 * One range of a source file, from its first character up to, and without, its
 * end. Lines and columns count from one, and a column counts UTF-16 characters.
 */
public record SourceRange(int startLine, int startColumn, int endLine, int endColumn) {
}
