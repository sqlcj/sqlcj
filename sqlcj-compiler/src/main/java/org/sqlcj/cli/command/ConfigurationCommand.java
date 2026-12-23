package org.sqlcj.cli.command;

import org.sqlcj.compiler.CompilationException;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigFileLocator;
import org.sqlcj.config.ConfigLoader;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.YamlConfigLoader;
import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * A command that reads one configuration file and reports its diagnostics on
 * standard error.
 */
abstract class ConfigurationCommand implements Callable<Integer> {

    /**
     * How a user of the command line tool names a configuration file
     * explicitly, which completes the advice of the conflict diagnostic.
     */
    private static final String CONFIG_FILE_OVERRIDE = "pass --config";

    private final ConfigLoader configLoader = new YamlConfigLoader();

    @Spec
    CommandSpec spec;

    @Option(
        names = "--config",
        paramLabel = "<path>",
        description = """
            Configuration file to generate from. A relative path is \
            resolved against the current directory, while relative paths \
            inside the file are resolved against its own directory. \
            Without this option, sqlcj.yaml or sqlcj.yml in the current \
            directory is used, and holding both is an error.\
            """
    )
    Path configFile;

    /** Runs the command on the loaded configuration and returns its exit code. */
    abstract int run(SqlcjCompiler compiler, Config config, Path file);

    @Override
    public final Integer call() {
        try {
            Path file = configFile == null
                ? ConfigFileLocator.locate(Path.of("").toAbsolutePath(), CONFIG_FILE_OVERRIDE)
                : configFile;

            Config config = configLoader.load(file);

            return run(new SqlcjCompiler(), config, file);
        } catch (ConfigurationException e) {
            spec.commandLine()
                .getErr()
                .println("sqlcj: " + e.getMessage());

            return CommandLine.ExitCode.SOFTWARE;
        } catch (CompilationException e) {
            PrintWriter err = spec.commandLine().getErr();

            for (String diagnostic : e.diagnostics()) {
                err.println("sqlcj: " + diagnostic);
            }

            return CommandLine.ExitCode.SOFTWARE;
        }
    }
}
