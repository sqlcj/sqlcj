package org.sqlcj.cli.command;

import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.verify.ConnectionSettings;
import org.sqlcj.verify.QueryVerifier;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;

import java.nio.file.Path;

@Command(
    name = "verify",
    description = "Compare every query with a migrated PostgreSQL database, without changing it",
    footer = "The password is read from SQLCJ_DATABASE_PASSWORD."
)
public class VerifyCommand extends ConfigurationCommand {

    @Option(
        names = "--url",
        paramLabel = "<jdbc-url>",
        description = """
            JDBC URL of the database, without a password. The default is \
            SQLCJ_DATABASE_URL.\
            """
    )
    String url;

    @Option(
        names = "--user",
        paramLabel = "<name>",
        description = "User to connect as. The default is SQLCJ_DATABASE_USER."
    )
    String user;

    @Override
    int run(SqlcjCompiler compiler, Config config, Path file) {
        ConnectionSettings settings = settings();

        new QueryVerifier().verify(compiler.analyze(config, file), settings);

        return CommandLine.ExitCode.OK;
    }

    private ConnectionSettings settings() {
        try {
            return ConnectionSettings.resolve(url, user, System.getenv());
        } catch (IllegalArgumentException e) {
            throw new ParameterException(spec.commandLine(), e.getMessage());
        }
    }
}
