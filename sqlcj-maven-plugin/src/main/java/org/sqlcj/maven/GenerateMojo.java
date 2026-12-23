package org.sqlcj.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;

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
public class GenerateMojo extends SqlcjMojo {

    private static final String RUNTIME_GROUP_ID = "org.sqlcj";

    private static final String RUNTIME_ARTIFACT_ID = "sqlcj-runtime";

    /** This plugin's own version, which the runtime of a project must match. */
    @Parameter(defaultValue = "${plugin.version}", readonly = true, required = true)
    String pluginVersion;

    public GenerateMojo() {
        super("generation");
    }

    @Override
    void run() throws MojoFailureException {
        checkRuntimeVersion();

        Path file = configurationFile();

        Config config = load(file);

        new SqlcjCompiler().compile(config, file);

        registerSourceRoot(config);
    }

    @Override
    void skipped() {
        registerSourceRoot(load(configurationFile()));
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

    private void registerSourceRoot(Config config) {
        project.addCompileSourceRoot(config.java().out());
    }
}
