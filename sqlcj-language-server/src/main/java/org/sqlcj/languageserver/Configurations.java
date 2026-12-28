package org.sqlcj.languageserver;

import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigFileLocator;
import org.sqlcj.config.ConfigLoader;
import org.sqlcj.config.YamlConfigLoader;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Finds and loads the configurations that open documents lead to. */
final class Configurations {

    private final ConfigLoader configLoader;

    Configurations() {
        this(new YamlConfigLoader());
    }

    Configurations(ConfigLoader configLoader) {
        this.configLoader = configLoader;
    }

    /** The configuration file each document leads to, each once. */
    static Set<Path> nearest(Set<Path> documents) {
        Set<Path> configurations = new LinkedHashSet<>();

        for (Path document : documents) {
            nearest(document).stream().findFirst().ifPresent(configurations::add);
        }

        return configurations;
    }

    /**
     * The configuration files of the first directory above a document that
     * holds one, and none when no directory does.
     */
    private static List<Path> nearest(Path document) {
        for (Path directory = document.getParent(); directory != null; directory = directory.getParent()) {
            List<Path> files = ConfigFileLocator.existing(directory);

            if (!files.isEmpty()) {
                return files;
            }
        }

        return List.of();
    }

    /** Loads a file {@link #nearest(Set)} found. */
    Config loadNearest(Path configFile) {
        // Refuses a directory that holds both names.
        ConfigFileLocator.locate(configFile.getParent(), "rename one");

        return load(configFile);
    }

    /** Loads a file whatever its name is. */
    Config load(Path configFile) {
        return configLoader.load(configFile);
    }
}
