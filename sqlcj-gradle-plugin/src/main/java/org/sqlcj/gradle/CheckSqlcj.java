package org.sqlcj.gradle;

import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.process.ExecOperations;

import javax.inject.Inject;

/**
 * Checks the project's configuration, schemas, and queries without writing
 * files, as the {@code check} command of the command line tool does.
 */
@UntrackedTask(because = "It reads the generated output, which is the output of generateSqlcj")
public abstract class CheckSqlcj extends SqlcjTask {

    @Inject
    public CheckSqlcj(ExecOperations execOperations) {
        super(execOperations);
    }

    @TaskAction
    public void check() {
        if (run("check") != 0) {
            throw failure("check");
        }
    }
}
