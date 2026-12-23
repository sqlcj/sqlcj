package org.sqlcj.gradle;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;
import org.gradle.work.DisableCachingByDefault;

import javax.inject.Inject;

/**
 * Generates Java sources from the project's SQL, as the {@code generate}
 * command of the command line tool does: the same configuration file, found by
 * the same rule, the same output, and the same diagnostics.
 *
 * <p>Generation is refused where the project's resolved sqlcj runtime has
 * another version than this plugin, so that generated code and the runtime it
 * calls always come from one sqlcj release.
 */
@DisableCachingByDefault(
    because = "Generating is as expensive as unpacking the output from a build cache entry"
)
public abstract class GenerateSqlcj extends SqlcjTask {

    @Inject
    public GenerateSqlcj(ExecOperations execOperations) {
        super(execOperations);
    }

    /** This plugin's own version, which the runtime of a project must match. */
    @Input
    public abstract Property<String> getPluginVersion();

    /**
     * The version of the sqlcj runtime the project's compile classpath
     * resolves, absent where the project resolves no sqlcj runtime at all.
     */
    @Input
    @Optional
    public abstract Property<String> getRuntimeVersion();

    /** The configured {@code java.out}, which the generated sources are written to. */
    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @TaskAction
    public void generate() {
        checkRuntimeVersion();

        if (run("generate") != 0) {
            throw failure("generation");
        }
    }

    /**
     * Refuses to generate where the sqlcj runtime the project resolves has
     * another version than this plugin, since generated code is written
     * against one runtime. A project that does not resolve the runtime at all
     * is not checked: its generated code cannot compile, and the compiler says
     * why.
     */
    private void checkRuntimeVersion() {
        String runtimeVersion = getRuntimeVersion().getOrNull();
        String pluginVersion = getPluginVersion().get();

        if (runtimeVersion == null || runtimeVersion.equals(pluginVersion)) {
            return;
        }

        getLogger().error(
            ("sqlcj: The project uses sqlcj-runtime %s, but the org.sqlcj Gradle plugin is %s; "
                + "use one sqlcj version for both, for example by importing "
                + "org.sqlcj:sqlcj-bom %s as a platform and applying the plugin at the same "
                + "version").formatted(runtimeVersion, pluginVersion, pluginVersion)
        );

        throw failure("generation");
    }
}
