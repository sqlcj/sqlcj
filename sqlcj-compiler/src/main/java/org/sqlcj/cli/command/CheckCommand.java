package org.sqlcj.cli.command;

import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import picocli.CommandLine;
import picocli.CommandLine.Command;

import java.nio.file.Path;

@Command(
    name = "check",
    description = "Check the configuration, schemas, and queries without writing files"
)
public class CheckCommand extends ConfigurationCommand {

    @Override
    int run(SqlcjCompiler compiler, Config config, Path file) {
        compiler.check(config, file);

        return CommandLine.ExitCode.OK;
    }
}
