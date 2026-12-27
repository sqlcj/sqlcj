package org.sqlcj.compiler;

import org.sqlcj.diagnostic.SourceRange;

import java.nio.file.Path;

/**
 * One query of a configuration and the method generated for it, whether or not
 * it has been generated yet.
 *
 * @param queriesPath the absolute, normalized path of the query's file
 * @param name the range of the query's name in that file
 * @param repositoryPath the absolute, normalized path of the repository
 * @param method the name of the query's method in that repository
 */
public record QueryMethod(
    Path queriesPath,
    SourceRange name,
    Path repositoryPath,
    String method
) {
}
