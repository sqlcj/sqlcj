package org.sqlcj.maven;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigFileLocator;
import org.sqlcj.config.ConfigLoader;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.YamlConfigLoader;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * A goal that reads one configuration file, found by the command line tool's
 * own rule, and reports its diagnostics as that tool prints them.
 */
abstract class SqlcjMojo extends AbstractMojo {

    /**
     * How a user of this plugin names a configuration file explicitly, which
     * completes the advice of the conflict diagnostic.
     */
    private static final String CONFIG_FILE_OVERRIDE = "set configFile (-Dsqlcj.config)";

    private final ConfigLoader configLoader = new YamlConfigLoader();

    /** What the goal does, as its messages name it. */
    private final String activity;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    /**
     * Configuration file to read. A relative path is resolved against the
     * project's base directory, while relative paths inside the file are
     * resolved against its own directory. Without this parameter,
     * {@code sqlcj.yaml} or {@code sqlcj.yml} in the project's base directory
     * is used, and holding both is an error.
     */
    @Parameter(property = "sqlcj.config")
    File configFile;

    /**
     * Skips the goal, writing and deleting nothing. A skipped {@code generate}
     * still reads the configuration and registers its output directory as a
     * compile source root, so that a build compiles what an earlier run
     * generated. A skipped {@code check}, {@code diff}, or {@code verify} reads
     * nothing.
     */
    @Parameter(property = "sqlcj.skip", defaultValue = "false")
    boolean skip;

    SqlcjMojo(String activity) {
        this.activity = activity;
    }

    @Override
    public final void execute() throws MojoFailureException {
        try {
            if (skip) {
                getLog().info("Skipping sqlcj " + activity);

                skipped();

                return;
            }

            run();
        } catch (ConfigurationException e) {
            throw failure(List.of(e.getMessage()));
        } catch (CompilationException e) {
            throw failure(e.diagnostics());
        }
    }

    abstract void run() throws MojoFailureException;

    /** What a skipped goal still does, which is nothing by default. */
    void skipped() {
    }

    /**
     * The configuration file to read: the one {@code configFile} names,
     * resolved against the project's base directory, or else the one the
     * command line tool's own rule finds there.
     */
    final Path configurationFile() {
        Path baseDirectory = project.getBasedir()
            .toPath()
            .toAbsolutePath()
            .normalize();

        if (configFile == null) {
            return ConfigFileLocator.locate(baseDirectory, CONFIG_FILE_OVERRIDE);
        }

        return baseDirectory.resolve(configFile.toPath());
    }

    final Config load(Path file) {
        return configLoader.load(file);
    }

    /**
     * Reports every diagnostic of a failure as the command line tool prints it
     * and fails the goal, with a message rather than an error, so that Maven
     * reports a mistake in the project's own SQL or configuration without a
     * stack trace.
     */
    final MojoFailureException failure(List<String> diagnostics) {
        for (String diagnostic : diagnostics) {
            getLog().error("sqlcj: " + diagnostic);
        }

        return new MojoFailureException(
            "sqlcj %s failed; see the diagnostics above".formatted(activity)
        );
    }
}
