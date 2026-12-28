package org.sqlcj.languageserver;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.diagnostic.SourceRange;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Analyzes the configurations that open documents lead to. */
final class DiagnosticsAnalysis {

    private static final String SOURCE = "sqlcj";

    private static final String INTERNAL_ERROR = "Internal error while analyzing this configuration; "
        + "please report this sqlcj defect";

    private final Configurations configurations;
    private final SqlcjCompiler compiler = new SqlcjCompiler();

    DiagnosticsAnalysis() {
        this(new Configurations());
    }

    DiagnosticsAnalysis(Configurations configurations) {
        this.configurations = configurations;
    }

    /**
     * The diagnostics of every file that has any, equal ones once.
     *
     * @param texts the text of each open document by its absolute, normalized
     *     path
     */
    Map<Path, Set<Diagnostic>> run(Map<Path, String> texts) {
        Map<Path, Set<Diagnostic>> found = new LinkedHashMap<>();

        for (Path configFile : Configurations.nearest(texts.keySet())) {
            analyze(configFile, texts, found);
        }

        return found;
    }

    private void analyze(Path configFile, Map<Path, String> texts, Map<Path, Set<Diagnostic>> found) {
        try {
            Config config = configurations.loadNearest(configFile);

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
            add(found, configFile, line(Math.max(e.line() - 1, 0)), e.getMessage());
        } catch (RuntimeException e) {
            e.printStackTrace();
            add(found, configFile, line(0), INTERNAL_ERROR);
        }
    }

    private static void add(Map<Path, Set<Diagnostic>> found, Path file, Range range, String message) {
        found.computeIfAbsent(file, path -> new LinkedHashSet<>())
            .add(new Diagnostic(range, message, DiagnosticSeverity.Error, SOURCE));
    }

    /** The range of a diagnostic, which is its whole line when it knows no other. */
    private static Range range(org.sqlcj.diagnostic.Diagnostic detail) {
        SourceRange range = detail.range();

        return range == null
            ? line(Math.max(detail.line() - 1, 0))
            : range(range);
    }

    /** A range in the protocol's lines and characters, which count from zero. */
    static Range range(SourceRange range) {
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
