package org.sqlcj.maven;

import org.apache.maven.plugins.annotations.Mojo;
import org.sqlcj.compiler.SqlcjCompiler;

import java.nio.file.Path;

/**
 * Checks the project's configuration, schemas, and queries without writing
 * files, as the {@code check} command of the command line tool does.
 */
@Mojo(name = "check", threadSafe = true)
public class CheckMojo extends SqlcjMojo {

    public CheckMojo() {
        super("check");
    }

    @Override
    void run() {
        Path file = configurationFile();

        new SqlcjCompiler().check(load(file), file);
    }
}
