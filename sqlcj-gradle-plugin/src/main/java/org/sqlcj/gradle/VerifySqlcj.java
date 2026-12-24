package org.sqlcj.gradle;

import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.api.tasks.options.Option;
import org.gradle.process.ExecOperations;

import javax.inject.Inject;
import java.util.ArrayList;
import java.util.List;

/**
 * Compares every query with a migrated PostgreSQL database, without changing
 * it, as the {@code verify} command of the command line tool does. It writes no
 * file.
 *
 * <p>The command itself reads the {@code SQLCJ_DATABASE_URL},
 * {@code SQLCJ_DATABASE_USER}, and {@code SQLCJ_DATABASE_PASSWORD} environment
 * variables, which it inherits from the build. The password has no property, so
 * that no build file, command line, or configuration cache entry holds it.
 */
@UntrackedTask(because = "Gradle cannot see changes in a database")
public abstract class VerifySqlcj extends SqlcjTask {

    @Inject
    public VerifySqlcj(ExecOperations execOperations) {
        super(execOperations);
    }

    /**
     * JDBC URL of the database, without a password. Without this property, the
     * command reads {@code SQLCJ_DATABASE_URL}.
     */
    @Input
    @Optional
    @Option(
        option = "url", description = "JDBC URL of the database, without a password. The default is SQLCJ_DATABASE_URL."
    )
    public abstract Property<String> getUrl();

    /**
     * User to connect as. Without this property, the command reads
     * {@code SQLCJ_DATABASE_USER}.
     */
    @Input
    @Optional
    @Option(option = "user", description = "User to connect as. The default is SQLCJ_DATABASE_USER.")
    public abstract Property<String> getUser();

    @TaskAction
    public void verify() {
        List<String> options = new ArrayList<>();

        if (getUrl().isPresent()) {
            options.addAll(List.of("--url", getUrl().get()));
        }

        if (getUser().isPresent()) {
            options.addAll(List.of("--user", getUser().get()));
        }

        if (run("verify", options.toArray(String[]::new)) != 0) {
            throw failure("verify");
        }
    }
}
