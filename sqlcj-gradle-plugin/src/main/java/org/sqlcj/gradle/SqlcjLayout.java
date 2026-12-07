package org.sqlcj.gradle;

import java.io.Serializable;
import java.util.List;

/**
 * What one project's configuration file states about generation: the inputs
 * and the output of the {@code generateSqlcj} task.
 *
 * <p>Every path is absolute, as the configuration loader resolves it, and the
 * whole value is serializable, with a mutable list Gradle can restore, so that
 * Gradle can keep it in a configuration cache entry.
 *
 * @param configFile the configuration file this layout was read from
 * @param sqlSources the schema sources and the query file of every configured
 *     group, in configuration order, each a file or a directory
 * @param outputDirectory the configured {@code java.out}
 */
public record SqlcjLayout(
    String configFile,
    List<String> sqlSources,
    String outputDirectory
) implements Serializable {
}
