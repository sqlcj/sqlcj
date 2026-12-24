package org.sqlcj.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.process.ExecOperations;
import org.gradle.process.ExecResult;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;

/**
 * A task that runs one command of the sqlcj command line tool over the
 * project's configuration file.
 *
 * <p>The tool runs in a JVM of its own over the {@code sqlcjCompiler}
 * classpath, so its output and its diagnostics are the command line's and its
 * classes stay off Gradle's own classpath.
 */
@DisableCachingByDefault(because = "Each task states its own reason")
public abstract class SqlcjTask extends DefaultTask {

    private static final String MAIN_CLASS = "org.sqlcj.Main";

    private final ExecOperations execOperations;

    SqlcjTask(ExecOperations execOperations) {
        this.execOperations = execOperations;
    }

    /** The configuration file to read. */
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

    /**
     * Runs one command of the tool, with the options it takes besides the
     * configuration file, and returns its exit code.
     */
    final int run(String command, String... options) {
        File configFile = getConfigFile().get().getAsFile();

        ExecResult result = execOperations.javaexec(spec -> {
            spec.setClasspath(getCompilerClasspath());
            spec.getMainClass().set(MAIN_CLASS);
            spec.args(command, "--config", configFile.getAbsolutePath());
            spec.args((Object[]) options);
            spec.setIgnoreExitValue(true);
        });

        return result.getExitValue();
    }

    /**
     * Fails the task after the diagnostics have been reported as the command
     * line tool prints them, so that Gradle reports a mistake in the project's
     * own SQL or configuration without a stack trace.
     */
    final GradleException failure(String activity) {
        return new GradleException(
            "sqlcj %s failed; see the diagnostics above".formatted(activity)
        );
    }
}
