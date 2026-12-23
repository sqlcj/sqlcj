package org.sqlcj.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.process.ExecOperations;

import javax.inject.Inject;

/**
 * Fails where the generated output is stale, listing the files
 * {@code generateSqlcj} would add, change, or remove, as the {@code diff}
 * command of the command line tool does. It writes no file.
 */
@UntrackedTask(because = "It reads the generated output, which is the output of generateSqlcj")
public abstract class DiffSqlcj extends SqlcjTask {

    /** The exit code with which the {@code diff} command reports stale output. */
    private static final int STALE_OUTPUT = 3;

    @Inject
    public DiffSqlcj(ExecOperations execOperations) {
        super(execOperations);
    }

    @TaskAction
    public void diff() {
        int exitCode = run("diff");

        if (exitCode == STALE_OUTPUT) {
            throw new GradleException("sqlcj output is stale; run generateSqlcj to update it");
        }

        if (exitCode != 0) {
            throw failure("diff");
        }
    }
}
