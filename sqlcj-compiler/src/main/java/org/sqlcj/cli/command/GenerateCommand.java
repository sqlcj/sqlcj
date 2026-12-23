package org.sqlcj.cli.command;

import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import picocli.CommandLine;
import picocli.CommandLine.Command;

import java.nio.file.Path;

@Command(
    name = "generate",
    description = "Generate Java sources from SQL queries"
)
public class GenerateCommand extends ConfigurationCommand {

    @Override
    int run(SqlcjCompiler compiler, Config config, Path file) {
        compiler.compile(config, file);

        return CommandLine.ExitCode.OK;
    }
}
