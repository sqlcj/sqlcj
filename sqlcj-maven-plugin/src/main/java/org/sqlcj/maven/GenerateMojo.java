package org.sqlcj.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigFileLocator;
import org.sqlcj.config.ConfigLoader;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.YamlConfigLoader;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * Generates Java sources from the project's SQL, as the {@code generate}
 * command of the command line tool does: the same configuration file, found by
 * the same rule, the same output, and the same diagnostics.
 *
 * <p>The generated output directory becomes a compile source root of the
 * project, so the build compiles it without further configuration.
 *
 * <p>Generation is refused where the project's resolved sqlcj runtime has
 * another version than this plugin, so that generated code and the runtime it
 * calls always come from one sqlcj release.
 */
@Mojo(
    name = "generate",
    defaultPhase = LifecyclePhase.GENERATE_SOURCES,
    threadSafe = true,
    requiresDependencyResolution = ResolutionScope.COMPILE
)
public class GenerateMojo extends AbstractMojo {

    /**
     * How a user of this plugin names a configuration file explicitly, which
     * completes the advice of the conflict diagnostic.
     */
    private static final String CONFIG_FILE_OVERRIDE = "set configFile (-Dsqlcj.config)";

    private static final String RUNTIME_GROUP_ID = "org.sqlcj";

    private static final String RUNTIME_ARTIFACT_ID = "sqlcj-runtime";

    private final ConfigLoader configLoader = new YamlConfigLoader();

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    /** This plugin's own version, which the runtime of a project must match. */
    @Parameter(defaultValue = "${plugin.version}", readonly = true, required = true)
    String pluginVersion;

    /**
     * Configuration file to generate from. A relative path is resolved against
     * the project's base directory, while relative paths inside the file are
     * resolved against its own directory. Without this parameter,
     * {@code sqlcj.yaml} or {@code sqlcj.yml} in the project's base directory
     * is used, and holding both is an error.
     */
    @Parameter(property = "sqlcj.config")
    File configFile;

    /**
     * Skips generation, writing and deleting nothing, so that a build compiles
     * what an earlier run generated. The configuration is still read, and its
     * output directory is still registered as a compile source root.
     */
    @Parameter(property = "sqlcj.skip", defaultValue = "false")
    boolean skip;

    @Override
    public void execute() throws MojoFailureException {
        try {
            if (skip) {
                getLog().info("Skipping sqlcj generation");

                registerSourceRoot(configLoader.load(configurationFile()));

                return;
            }

            checkRuntimeVersion();

            Path file = configurationFile();

            Config config = configLoader.load(file);

            new SqlcjCompiler().compile(config, file);

            registerSourceRoot(config);
        } catch (ConfigurationException e) {
            throw failure(List.of(e.getMessage()));
        } catch (CompilationException e) {
            throw failure(e.diagnostics());
        }
    }

    /**
     * Refuses to generate where the sqlcj runtime the project resolves has
     * another base version than this plugin, since generated code is written
     * against one runtime. A project that does not resolve the runtime at all
     * is not checked: its generated code cannot compile, and the compiler says
     * why.
     */
    private void checkRuntimeVersion() throws MojoFailureException {
        for (Artifact artifact : project.getArtifacts()) {
            if (
                !RUNTIME_GROUP_ID.equals(artifact.getGroupId())
                    || !RUNTIME_ARTIFACT_ID.equals(artifact.getArtifactId())
            ) {
                continue;
            }

            String runtimeVersion = artifact.getBaseVersion();

            if (!pluginVersion.equals(runtimeVersion)) {
                throw failure(
                    List.of(
                        ("The project uses sqlcj-runtime %s, but sqlcj-maven-plugin is %s; "
                            + "use one sqlcj version for both, for example by importing "
                            + "org.sqlcj:sqlcj-bom %s and setting the plugin to the same version")
                            .formatted(runtimeVersion, pluginVersion, pluginVersion)
                    )
                );
            }

            return;
        }
    }

    /**
     * The configuration file to generate from: the one {@code configFile}
     * names, resolved against the project's base directory, or else the one the
     * command line tool's own rule finds there.
     */
    private Path configurationFile() {
        Path baseDirectory = project.getBasedir()
            .toPath()
            .toAbsolutePath()
            .normalize();

        if (configFile == null) {
            return ConfigFileLocator.locate(baseDirectory, CONFIG_FILE_OVERRIDE);
        }

        return baseDirectory.resolve(configFile.toPath());
    }

    private void registerSourceRoot(Config config) {
        project.addCompileSourceRoot(config.java().out());
    }

    /**
     * Reports every diagnostic of a failure as the command line tool prints it
     * and fails the goal, with a message rather than an error, so that Maven
     * reports a mistake in the project's own SQL or configuration without a
     * stack trace.
     */
    private MojoFailureException failure(List<String> diagnostics) {
        for (String diagnostic : diagnostics) {
            getLog().error("sqlcj: " + diagnostic);
        }

        return new MojoFailureException("sqlcj generation failed; see the diagnostics above");
    }
}
