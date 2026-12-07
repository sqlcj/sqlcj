package org.sqlcj.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;
import org.gradle.process.ExecResult;
import org.gradle.work.DisableCachingByDefault;

import javax.inject.Inject;
import java.io.File;

/**
 * Generates Java sources from the project's SQL, as the {@code generate}
 * command of the command line tool does: the same configuration file, found by
 * the same rule, the same output, and the same diagnostics.
 *
 * <p>The tool runs in a JVM of its own over the {@code sqlcjCompiler}
 * classpath, so its output and its diagnostics are the command line's and its
 * classes stay off Gradle's own classpath.
 *
 * <p>Generation is refused where the project's resolved sqlcj runtime has
 * another version than this plugin, so that generated code and the runtime it
 * calls always come from one sqlcj release.
 */
@DisableCachingByDefault(
    because = "Generating is as expensive as unpacking the output from a build cache entry"
)
public abstract class GenerateSqlcj extends DefaultTask {

    private static final String MAIN_CLASS = "org.sqlcj.Main";

    private final ExecOperations execOperations;

    @Inject
    public GenerateSqlcj(ExecOperations execOperations) {
        this.execOperations = execOperations;
    }

    /** The configuration file to generate from. */
    @InputFile
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract RegularFileProperty getConfigFile();

    /**
     * The schema sources and the query files the configuration file names,
     * each a file or a directory of SQL files.
     */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSqlSources();

    /** The sqlcj command line tool to run. */
    @Classpath
    public abstract ConfigurableFileCollection getCompilerClasspath();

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

        File configFile = getConfigFile().get().getAsFile();

        ExecResult result = execOperations.javaexec(spec -> {
            spec.setClasspath(getCompilerClasspath());
            spec.getMainClass().set(MAIN_CLASS);
            spec.args("generate", "--config", configFile.getAbsolutePath());
            spec.setIgnoreExitValue(true);
        });

        if (result.getExitValue() != 0) {
            throw failure();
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

        throw failure();
    }

    /**
     * Fails the task after the diagnostics have been reported as the command
     * line tool prints them, so that Gradle reports a mistake in the project's
     * own SQL or configuration without a stack trace.
     */
    private GradleException failure() {
        return new GradleException("sqlcj generation failed; see the diagnostics above");
    }
}
