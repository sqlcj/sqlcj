package org.sqlcj.maven;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.compiler.StaleFile;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Fails where the generated output is stale, listing the files the
 * {@code generate} goal would add, change, or remove, as the {@code diff}
 * command of the command line tool does. It writes no file.
 */
@Mojo(name = "diff", threadSafe = true)
public class DiffMojo extends SqlcjMojo {

    public DiffMojo() {
        super("diff");
    }

    @Override
    void run() throws MojoFailureException {
        Path file = configurationFile();

        List<StaleFile> staleFiles = new SqlcjCompiler().diff(load(file), file);

        if (staleFiles.isEmpty()) {
            return;
        }

        for (StaleFile staleFile : staleFiles) {
            getLog().error(
                staleFile.change().name().toLowerCase(Locale.ROOT) + " " + staleFile.path()
            );
        }

        throw new MojoFailureException(
            "sqlcj output is stale; run the generate goal (mvn sqlcj:generate) to update it"
        );
    }
}
