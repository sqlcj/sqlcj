package org.sqlcj.maven;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.verify.ConnectionSettings;
import org.sqlcj.verify.QueryVerifier;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Compares every query with a migrated PostgreSQL database, without changing
 * it, as the {@code verify} command of the command line tool does. It writes no
 * file.
 *
 * <p>The password is read from the {@code SQLCJ_DATABASE_PASSWORD} environment
 * variable alone, so that no POM and no command line holds it.
 */
@Mojo(name = "verify", threadSafe = true)
public class VerifyMojo extends SqlcjMojo {

    /**
     * JDBC URL of the database, without a password, which
     * {@code SQLCJ_DATABASE_PASSWORD} holds. The default is the
     * {@code SQLCJ_DATABASE_URL} environment variable.
     */
    @Parameter(property = "sqlcj.url")
    String url;

    /**
     * User to connect as. The default is the {@code SQLCJ_DATABASE_USER}
     * environment variable.
     */
    @Parameter(property = "sqlcj.user")
    String user;

    public VerifyMojo() {
        super("verify");
    }

    @Override
    void run() throws MojoFailureException {
        Path file = configurationFile();
        Config config = load(file);
        ConnectionSettings settings = settings();

        new QueryVerifier().verify(new SqlcjCompiler().analyze(config, file), settings);
    }

    private ConnectionSettings settings() throws MojoFailureException {
        try {
            return ConnectionSettings.resolve(url, user, environment());
        } catch (IllegalArgumentException e) {
            throw failure(List.of(e.getMessage()));
        }
    }

    /** A method rather than a field, which Maven could set from a POM. */
    Map<String, String> environment() {
        return System.getenv();
    }
}
