package org.sqlcj.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * The configuration file of a directory, when no configuration file was named
 * explicitly.
 *
 * <p>A directory declares its configuration as either {@code sqlcj.yaml} or
 * {@code sqlcj.yml}. Neither name takes precedence, so a directory that holds
 * both is refused instead of chosen between.
 */
public final class ConfigFileLocator {

    private static final String YAML_NAME = "sqlcj.yaml";

    private static final String YML_NAME = "sqlcj.yml";

    private ConfigFileLocator() {
    }

    /**
     * The configuration file to load from {@code directory}.
     *
     * @param override how the caller's own user names a configuration file
     *     explicitly, such as {@code pass --config}, which completes the
     *     advice of the conflict diagnostic, so that the advice can be
     *     followed where the caller runs
     * @throws ConfigurationException if the directory holds both supported
     *     names or neither of them
     */
    public static Path locate(Path directory, String override) {
        Path base = directory.toAbsolutePath().normalize();
        List<Path> existing = existing(base);

        if (existing.size() > 1) {
            throw new ConfigurationException(
                "Conflicting configuration files: %s and %s: remove one or %s"
                    .formatted(existing.get(0), existing.get(1), override)
            );
        }

        if (!existing.isEmpty()) {
            return existing.get(0);
        }

        throw new ConfigurationException(
            "Cannot find configuration file: %s: neither %s nor %s exists"
                .formatted(base, YAML_NAME, YML_NAME)
        );
    }

    /**
     * The files {@code directory} holds under a supported name, absolute and
     * normalized, {@code sqlcj.yaml} first, and none when it holds neither.
     */
    public static List<Path> existing(Path directory) {
        Path base = directory.toAbsolutePath().normalize();

        return Stream.of(YAML_NAME, YML_NAME)
            .map(base::resolve)
            .filter(Files::exists)
            .toList();
    }
}
