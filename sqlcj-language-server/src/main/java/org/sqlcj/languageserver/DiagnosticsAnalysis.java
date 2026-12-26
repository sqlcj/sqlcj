package org.sqlcj.languageserver;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigFileLocator;
import org.sqlcj.config.ConfigLoader;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.YamlConfigLoader;
import org.sqlcj.diagnostic.SourceRange;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Analyzes the configurations that open documents lead to. */
final class DiagnosticsAnalysis {

    private static final String SOURCE = "sqlcj";

    private static final String INTERNAL_ERROR = "Internal error while analyzing this configuration; "
        + "please report this sqlcj defect";

    private final ConfigLoader configLoader = new YamlConfigLoader();
    private final SqlcjCompiler compiler = new SqlcjCompiler();

    /**
     * The diagnostics of every file that has any, equal ones once.
     *
     * @param texts the text of each open document by its absolute, normalized
     *     path
     */
    Map<Path, Set<Diagnostic>> run(Map<Path, String> texts) {
        Set<List<Path>> configurations = new LinkedHashSet<>();

        for (Path document : texts.keySet()) {
            configurations.add(nearestConfiguration(document));
        }

        Map<Path, Set<Diagnostic>> found = new LinkedHashMap<>();

        for (List<Path> files : configurations) {
            if (!files.isEmpty()) {
                analyze(files.get(0), texts, found);
            }
        }

        return found;
    }

    /**
     * The configuration files of the first directory above a document that
     * holds one, and none when no directory does.
     */
    private static List<Path> nearestConfiguration(Path document) {
        for (Path directory = document.getParent(); directory != null; directory = directory.getParent()) {
            List<Path> files = ConfigFileLocator.existing(directory);

            if (!files.isEmpty()) {
                return files;
            }
        }

        return List.of();
    }

    private void analyze(Path configFile, Map<Path, String> texts, Map<Path, Set<Diagnostic>> found) {
        try {
            // Refuses a directory that holds both names.
            ConfigFileLocator.locate(configFile.getParent(), "rename one");

            Config config = configLoader.load(configFile);

            compiler.analyze(config, configFile, texts);
        } catch (CompilationException e) {
            for (org.sqlcj.diagnostic.Diagnostic detail : e.details()) {
                add(
                    found,
                    detail.file() == null ? configFile : detail.file(),
                    range(detail),
                    detail.message()
                );
            }
        } catch (ConfigurationException e) {
            add(found, configFile, line(0), e.getMessage());
        } catch (RuntimeException e) {
            e.printStackTrace();
            add(found, configFile, line(0), INTERNAL_ERROR);
        }
    }

    private static void add(Map<Path, Set<Diagnostic>> found, Path file, Range range, String message) {
        found.computeIfAbsent(file, path -> new LinkedHashSet<>())
            .add(new Diagnostic(range, message, DiagnosticSeverity.Error, SOURCE));
    }

    /** The range in the protocol's lines and characters, which count from zero. */
    private static Range range(org.sqlcj.diagnostic.Diagnostic detail) {
        SourceRange range = detail.range();

        if (range == null) {
            return line(Math.max(detail.line() - 1, 0));
        }

        return new Range(
            new Position(range.startLine() - 1, range.startColumn() - 1),
            new Position(range.endLine() - 1, range.endColumn() - 1)
        );
    }

    /** A whole line. The protocol cuts a character past its end back to the end. */
    private static Range line(int line) {
        return new Range(new Position(line, 0), new Position(line, Integer.MAX_VALUE));
    }
}
