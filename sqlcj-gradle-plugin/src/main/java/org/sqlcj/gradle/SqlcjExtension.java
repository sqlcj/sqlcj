package org.sqlcj.gradle;

import org.gradle.api.file.RegularFileProperty;

/**
 * How a project configures sqlcj generation, as the {@code sqlcj} block.
 *
 * <p>The schema, the queries, and the output directory are stated in the
 * configuration file itself, so this block names only the file.
 */
public abstract class SqlcjExtension {

    /**
     * Configuration file to generate from. A relative path is resolved against
     * the project directory, while relative paths inside the file are resolved
     * against its own directory. Without this property, {@code sqlcj.yaml} or
     * {@code sqlcj.yml} in the project directory is used, and holding both is
     * an error.
     */
    public abstract RegularFileProperty getConfigFile();
}
