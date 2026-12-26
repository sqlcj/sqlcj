package org.sqlcj.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConfigFileLocatorTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldListTheConfigurationFilesOfADirectory() throws IOException {
        assertEquals(List.of(), ConfigFileLocator.existing(tempDir));

        Path yml = Files.createFile(tempDir.resolve("sqlcj.yml"));

        assertEquals(List.of(yml), ConfigFileLocator.existing(tempDir));

        Path yaml = Files.createFile(tempDir.resolve("sqlcj.yaml"));

        assertEquals(List.of(yaml, yml), ConfigFileLocator.existing(tempDir));
    }
}
