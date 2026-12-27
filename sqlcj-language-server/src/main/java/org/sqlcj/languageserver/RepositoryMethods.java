package org.sqlcj.languageserver;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.Trees;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads where a repository on disk declares its methods, with the parser of the JDK. */
final class RepositoryMethods {

    private boolean reportedMissingCompiler;

    /**
     * The range of the name of each public method the repository class itself
     * declares, by that name and in source order. There is none when the file
     * cannot be read or when Java runs without its compiler.
     */
    Map<String, Range> read(Path repository) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();

        if (compiler == null) {
            reportMissingCompiler();

            return Map.of();
        }

        String source;

        try {
            source = Files.readString(repository);
        } catch (IOException e) {
            return Map.of();
        }

        try (
            StandardJavaFileManager files = compiler.getStandardFileManager(
                diagnostic -> {
                },
                null,
                StandardCharsets.UTF_8
            )
        ) {
            JavacTask task = (JavacTask) compiler.getTask(
                null,
                files,
                diagnostic -> {
                },
                List.of("-proc:none"),
                null,
                List.of(new SourceText(repository, source))
            );
            Map<String, Range> methods = new LinkedHashMap<>();

            for (CompilationUnitTree unit : task.parse()) {
                addMethods(unit, Trees.instance(task).getSourcePositions(), source, methods);
            }

            return methods;
        } catch (IOException e) {
            return Map.of();
        }
    }

    private void reportMissingCompiler() {
        if (!reportedMissingCompiler) {
            reportedMissingCompiler = true;

            System.err.println(
                "Navigation between queries and generated methods needs a JDK: "
                    + "this Java has no compiler (module jdk.compiler)"
            );
        }
    }

    private static void addMethods(
        CompilationUnitTree unit,
        SourcePositions positions,
        String source,
        Map<String, Range> methods
    ) {
        for (Tree type : unit.getTypeDecls()) {
            if (!(type instanceof ClassTree repository)) {
                continue;
            }

            for (Tree member : repository.getMembers()) {
                if (
                    member instanceof MethodTree method
                        && method.getReturnType() != null
                        && method.getModifiers().getFlags().contains(Modifier.PUBLIC)
                ) {
                    String name = method.getName().toString();
                    int returnTypeEnd = (int) positions.getEndPosition(unit, method.getReturnType());

                    methods.put(name, range(unit.getLineMap(), source.indexOf(name, returnTypeEnd), name));
                }
            }
        }
    }

    private static Range range(LineMap lines, int start, String name) {
        long line = lines.getLineNumber(start);

        // The line map's own columns expand tabs.
        int character = (int) (start - lines.getStartPosition(line));

        return new Range(
            new Position((int) line - 1, character),
            new Position((int) line - 1, character + name.length())
        );
    }

    /** A source file whose text was read already. */
    private static final class SourceText extends SimpleJavaFileObject {

        private final String text;

        private SourceText(Path file, String text) {
            super(file.toUri(), JavaFileObject.Kind.SOURCE);

            this.text = text;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return text;
        }
    }
}
