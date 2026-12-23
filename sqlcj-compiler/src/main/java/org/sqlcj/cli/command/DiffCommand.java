package org.sqlcj.cli.command;

import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.compiler.StaleFile;
import org.sqlcj.config.Config;
import picocli.CommandLine;
import picocli.CommandLine.Command;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

@Command(
    name = "diff",
    description = {
        "List the files generate would add, change, or remove",
        "Writes no file, and exits with 3 when it lists one."
    }
)
public class DiffCommand extends ConfigurationCommand {

    /** The exit code of stale output, which no diagnostic or usage error has. */
    private static final int STALE_OUTPUT = 3;

    @Override
    int run(SqlcjCompiler compiler, Config config, Path file) {
        List<StaleFile> staleFiles = compiler.diff(config, file);

        if (staleFiles.isEmpty()) {
            return CommandLine.ExitCode.OK;
        }

        PrintWriter out = spec.commandLine().getOut();

        for (StaleFile staleFile : staleFiles) {
            out.println(
                staleFile.change().name().toLowerCase(Locale.ROOT) + " " + staleFile.path()
            );
        }

        spec.commandLine()
            .getErr()
            .println(
                "sqlcj: Stale output: %s; run 'sqlcj generate' to update it"
                    .formatted(Path.of(config.java().out()))
            );

        return STALE_OUTPUT;
    }
}
