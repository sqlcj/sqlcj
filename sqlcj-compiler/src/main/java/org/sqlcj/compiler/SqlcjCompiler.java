package org.sqlcj.compiler;

import org.sqlcj.analysis.MissingTypesException;
import org.sqlcj.analysis.ParameterGroups;
import org.sqlcj.analysis.QueryAnalyzer;
import org.sqlcj.analysis.QueryGroupModel;
import org.sqlcj.analysis.QueryModel;
import org.sqlcj.analysis.UnknownColumnException;
import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.diagnostic.Diagnostic;
import org.sqlcj.diagnostic.SourceRange;
import org.sqlcj.generator.CodeGenerator;
import org.sqlcj.generator.GeneratedFile;
import org.sqlcj.generator.JavaCodeGenerator;
import org.sqlcj.generator.QueryNameException;
import org.sqlcj.io.GeneratedFileWriter;
import org.sqlcj.io.GeneratedOutputManifest;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryRejection;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.schema.parser.SchemaParseException;
import org.sqlcj.schema.parser.SchemaParser;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.SourcePositions;
import org.sqlcj.sql.SqlParseException;
import org.sqlcj.sql.SqlParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

public final class SqlcjCompiler {

    /**
     * The end of every internal-error diagnostic, which reports a failure sqlcj
     * itself did not foresee and therefore describes no input.
     */
    private static final String INTERNAL_ERROR_SUFFIX = "; please report this sqlcj defect";

    private final SourceLoader sourceLoader = new SourceLoader();
    private final ParameterGroups parameterGroups = new ParameterGroups();
    private final GeneratedFileWriter generatedFileWriter = new GeneratedFileWriter();
    private final GeneratedOutputManifest generatedOutputManifest = new GeneratedOutputManifest();

    private final SchemaParser schemaParser;

    /** Parses and analyzes the queries of one run through that run's parser. */
    private final QueryAnalysis queryAnalysis;

    /** The generator of one configured package, by that package's name. */
    private final Function<String, CodeGenerator> codeGenerators;

    public SqlcjCompiler() {
        this(
            new DdlSchemaParser(),
            SqlcjCompiler::defaultQueryAnalysis,
            JavaCodeGenerator::new
        );
    }

    SqlcjCompiler(
        SchemaParser schemaParser,
        QueryAnalysis queryAnalysis,
        Function<String, CodeGenerator> codeGenerators
    ) {
        this.schemaParser = schemaParser;
        this.queryAnalysis = queryAnalysis;
        this.codeGenerators = codeGenerators;
    }

    /** Parses one query's SQL source and analyzes it against its schema. */
    private static BiFunction<Query, Schema, QueryModel> defaultQueryAnalysis(SqlParser sqlParser) {
        QueryAnalyzer queryAnalyzer = new QueryAnalyzer(sqlParser);

        return (query, schema) -> {
            ParsedSql parsedSql = sqlParser.parse(query.sql());

            return queryAnalyzer.analyze(query, parsedSql, schema);
        };
    }

    /**
     * Generates every package of one configuration.
     *
     * <p>Every check of {@link #prepare} runs before the first write. The files
     * the previous manifests list that this run did not produce in any package
     * are then deleted, and the manifests of the packages no longer generated
     * after them, before the new manifests are written, so a failed write or
     * cleanup keeps the previous manifests for the next run.
     */
    public void compile(Config config, Path configFile) {
        Output output = prepare(config, configFile);
        Path outputDirectory = output.directory();
        List<GeneratedFile> files = output.files();

        for (GeneratedFile file : files) {
            write(file, outputDirectory);
        }

        deleteStale(outputDirectory, output.previousEntries(), paths(files));

        for (GeneratedOutputManifest.Abandoned manifest : output.abandoned()) {
            deleteManifest(manifest);
        }

        output.packages()
            .forEach(
                (packageName, packageFiles) -> writeManifest(
                    outputDirectory,
                    packageName,
                    output.configuration(),
                    paths(packageFiles)
                )
            );
    }

    /**
     * Reports what {@link #compile} would report before its first write, and
     * writes nothing.
     */
    public void check(Config config, Path configFile) {
        prepare(config, configFile);
    }

    /**
     * Loads and analyzes every configured entry, in configuration order, with
     * the diagnostics {@link #compile} has for its sources, and neither
     * generates anything nor looks at the output directory.
     */
    public List<AnalyzedSource> analyze(Config config, Path configFile) {
        return analyze(config, configFile, Map.of());
    }

    /**
     * Analyzes as {@link #analyze(Config, Path)} does, with the given texts in
     * place of the files they belong to, such as the unsaved text of an editor.
     * Every other file is read from disk.
     *
     * @param texts the text of each query or schema file by its path, which is
     *     absolute and normalized, as the configuration loader makes the
     *     configured ones. The file itself need not exist. A text for a path
     *     that is no source of this configuration is ignored, and that includes
     *     a migration its directory does not list.
     */
    public List<AnalyzedSource> analyze(Config config, Path configFile, Map<Path, String> texts) {
        List<Source> sources = sourceLoader.load(config, texts);
        List<QueryGroupModel> groups = analyzeSources(sources, config, configFile);
        List<AnalyzedSource> analyzed = new ArrayList<>(sources.size());

        for (int index = 0; index < sources.size(); index++) {
            analyzed.add(
                new AnalyzedSource(
                    sources.get(index).queriesPath().toAbsolutePath(),
                    config.sql().get(index).namespace(),
                    groups.get(index)
                )
            );
        }

        return List.copyOf(analyzed);
    }

    /**
     * The generated method of every query that has one, in configuration order
     * and then source order. The names follow from the configuration and the
     * query headers alone, so no schema file is read, and an error in the schema
     * or in the SQL of a query leaves the list as it is. An entry whose query
     * file cannot be read adds nothing, and neither does a query whose header is
     * rejected or whose name yields no Java name.
     *
     * @param texts as {@link #analyze(Config, Path, Map)} takes them
     */
    public List<QueryMethod> queryMethods(Config config, Map<Path, String> texts) {
        List<QueryMethod> methods = new ArrayList<>();

        for (SqlConfig entry : config.sql()) {
            List<Query> queries;

            try {
                queries = sourceLoader.loadQueries(entry, texts).queries();
            } catch (CompilationException e) {
                continue;
            }

            for (Query query : queries) {
                queryMethod(config, entry, query).ifPresent(methods::add);
            }
        }

        return List.copyOf(methods);
    }

    private static Optional<QueryMethod> queryMethod(Config config, SqlConfig entry, Query query) {
        Path repository;
        String method;

        try {
            repository = new JavaCodeGenerator(config.packageName(entry)).repositoryPath(entry.name());
            method = JavaCodeGenerator.methodName(query.name());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }

        return Optional.of(
            new QueryMethod(
                Path.of(entry.queries()).toAbsolutePath().normalize(),
                new SourceRange(
                    query.line(),
                    query.nameColumn(),
                    query.line(),
                    query.nameColumn() + query.name().length()
                ),
                Path.of(config.java().out()).resolve(repository).toAbsolutePath().normalize(),
                method
            )
        );
    }

    /**
     * The files {@link #compile} would add, change, or remove, the manifests
     * included, sorted by path, and none exactly when it would leave the output
     * directory as it is. Fails as {@link #check} does, and writes nothing.
     */
    public List<StaleFile> diff(Config config, Path configFile) {
        Output output = prepare(config, configFile);
        Path outputDirectory = output.directory();

        List<GeneratedFile> files = output.files();
        List<GeneratedFile> written = new ArrayList<>(files);

        output.packages()
            .forEach(
                (packageName, packageFiles) -> written.add(
                    generatedOutputManifest.render(
                        packageName,
                        output.configuration(),
                        paths(packageFiles)
                    )
                )
            );

        List<StaleFile> stale = new ArrayList<>();

        for (GeneratedFile file : written) {
            Optional<byte[]> existing = existing(file, outputDirectory);

            if (existing.isEmpty()) {
                stale.add(new StaleFile(StaleFile.Change.ADDED, outputDirectory.resolve(file.path())));
            } else if (!Arrays.equals(existing.get(), file.content().getBytes(StandardCharsets.UTF_8))) {
                stale.add(new StaleFile(StaleFile.Change.CHANGED, outputDirectory.resolve(file.path())));
            }
        }

        for (Path file : findStale(outputDirectory, output.previousEntries(), paths(files))) {
            stale.add(new StaleFile(StaleFile.Change.REMOVED, file));
        }

        for (GeneratedOutputManifest.Abandoned manifest : output.abandoned()) {
            stale.add(new StaleFile(StaleFile.Change.REMOVED, manifest.path()));
        }

        stale.sort(Comparator.comparing(StaleFile::path));

        return List.copyOf(stale);
    }

    /**
     * Compiles every configured entry and makes every check of the output
     * directory, and writes nothing, so a failure in a later source cannot
     * leave a mixture of previously generated and newly generated output.
     *
     * <p>Entries whose packages are equal generate one package, and every
     * package generates as a configuration file of its own would, with its own
     * generator and its own manifest.
     *
     * <p>The manifest of the previous run of every package is read, and so is
     * the manifest of every package this configuration generated before and no
     * longer does. A manifest a reader edited past its owner line is reported
     * instead.
     *
     * <p>Both ownership checks run over every package: a package another
     * configuration file generated is never regenerated, and a file at a
     * generated path is overwritten only when it carries the generated-code
     * notice, whether or not the previous manifest lists it.
     */
    private Output prepare(Config config, Path configFile) {
        List<Source> sources = sourceLoader.load(config);

        Map<String, List<GeneratedFile>> packages = generate(
            sources,
            analyzeSources(sources, config, configFile)
        );

        Path outputDirectory = Path.of(config.java().out());

        String configuration = generatedOutputManifest.configuration(outputDirectory, configFile);

        List<String> previousEntries = new ArrayList<>();

        for (String packageName : packages.keySet()) {
            Optional<GeneratedOutputManifest.Contents> previous = readManifest(outputDirectory, packageName);

            checkOwner(previous, outputDirectory, packageName, configuration);

            previous.ifPresent(contents -> previousEntries.addAll(contents.entries()));
        }

        checkHandWritten(files(packages), outputDirectory);

        List<GeneratedOutputManifest.Abandoned> abandoned = findAbandoned(
            outputDirectory,
            configuration,
            packages.keySet()
        );

        for (GeneratedOutputManifest.Abandoned manifest : abandoned) {
            previousEntries.addAll(manifest.entries());
        }

        return new Output(outputDirectory, configuration, packages, previousEntries, abandoned);
    }

    /** The files of every package, in the order of the packages. */
    private static List<GeneratedFile> files(Map<String, List<GeneratedFile>> packages) {
        return packages.values()
            .stream()
            .flatMap(List::stream)
            .toList();
    }

    private List<Path> paths(List<GeneratedFile> files) {
        return files.stream()
            .map(GeneratedFile::path)
            .toList();
    }

    /**
     * Rejects a package another configuration file generated into this output
     * directory, which would otherwise delete that configuration's files and
     * share its row and enum subpackages.
     */
    private void checkOwner(
        Optional<GeneratedOutputManifest.Contents> previous,
        Path outputDirectory,
        String packageName,
        String configuration
    ) {
        if (previous.isEmpty() || previous.get().configuration().equals(configuration)) {
            return;
        }

        throw new CompilationException(
            "Package '%s' in output directory %s is generated by configuration %s; "
                .formatted(
                    packageName,
                    outputDirectory,
                    outputDirectory.resolve(previous.get().configuration()).normalize()
                )
                + "give this configuration another java.package or java.out"
        );
    }

    /**
     * Rejects the first generated path, in generation order of each package in
     * turn, that holds a file sqlcj did not write, as every other pre-write
     * check stops at its first failure. The previous manifest's entries do not
     * excuse a path, so an entry a reader added by hand cannot cost a
     * hand-written file.
     */
    private void checkHandWritten(List<GeneratedFile> files, Path outputDirectory) {
        for (GeneratedFile file : files) {
            if (isReplaceable(file, outputDirectory)) {
                continue;
            }

            throw new CompilationException(
                "Cannot overwrite a file sqlcj did not generate: %s; "
                    .formatted(outputDirectory.resolve(file.path()))
                    + "delete it to let sqlcj generate it"
            );
        }
    }

    /**
     * Analyzes every entry of one run, in configuration order.
     *
     * <p>One SQL parser reads every query and every view query of the run and
     * is closed when the analysis ends or fails, so no parser of PostgreSQL's
     * grammar, and no thread of it, outlives a run.
     */
    private List<QueryGroupModel> analyzeSources(List<Source> sources, Config config, Path configFile) {
        try (SqlParser sqlParser = new SqlParser()) {
            return analyzeSources(
                sources,
                configFile,
                new TypeOverrideResolver(config, configFile, sqlParser),
                queryAnalysis.of(sqlParser)
            );
        }
    }

    /**
     * Analyzes every entry before any is generated, so that one run reports
     * every rejected query of every entry, in configuration order and then
     * header-line order, and generates nothing when any query was rejected. A
     * schema failure ends the run where it stands, because the queries of its
     * own entry cannot be analyzed without its schema; the rejections of the
     * entries analyzed before it are reported first. A type override that names
     * nothing ends the run by itself, as every other failure of the
     * configuration does.
     *
     * <p>Entries of the same schema files and namespace share one schema, so
     * the files are parsed once. A failure ends the run, so none is shared.
     */
    private List<QueryGroupModel> analyzeSources(
        List<Source> sources,
        Path configFile,
        TypeOverrideResolver typeOverrides,
        BiFunction<Query, Schema, QueryModel> analysis
    ) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        List<QueryGroupModel> groups = new ArrayList<>(sources.size());
        Map<SchemaInput, Schema> schemas = new HashMap<>();

        for (int index = 0; index < sources.size(); index++) {
            Source source = sources.get(index);
            Schema schema;

            try {
                schema = schemas.computeIfAbsent(
                    new SchemaInput(source.namespace(), source.schemaFiles()),
                    input -> parseSchema(source)
                );
            } catch (CompilationException e) {
                if (diagnostics.isEmpty()) {
                    throw e;
                }

                diagnostics.addAll(e.details());

                throw CompilationException.of(diagnostics);
            }

            schema = schema.withOverrides(typeOverrides.effective(index, schema));

            groups.add(analyze(source, schema, diagnostics, configFile, analysis));
        }

        typeOverrides.requireKnown();

        if (!diagnostics.isEmpty()) {
            throw CompilationException.of(diagnostics);
        }

        return groups;
    }

    /**
     * The files of each package, in generation order and keyed by the package's
     * name, in the order the entries first state the packages.
     *
     * <p>Generates one repository per configured query group, in configuration
     * order and with the generator of its package, followed by the row records
     * and the enum types the groups of each package share.
     */
    private Map<String, List<GeneratedFile>> generate(
        List<Source> sources,
        List<QueryGroupModel> groups
    ) {
        Map<String, CodeGenerator> generators = new LinkedHashMap<>();
        Map<String, List<GeneratedFile>> packages = new LinkedHashMap<>();
        Map<String, GeneratedRepository> generatedRepositories = new HashMap<>();

        for (int index = 0; index < sources.size(); index++) {
            Source source = sources.get(index);

            CodeGenerator codeGenerator = generators.computeIfAbsent(source.packageName(), codeGenerators);

            GeneratedFile file = generateRepository(source, groups.get(index), codeGenerator);

            checkGeneratedPath(source, file, generatedRepositories);

            packages.computeIfAbsent(source.packageName(), name -> new ArrayList<>()).add(file);
        }

        generators.forEach(
            (packageName, codeGenerator) -> packages.get(packageName)
                .addAll(generateShared(codeGenerator, packageName))
        );

        return packages;
    }

    /**
     * Generates the row records and the enum types the groups of one package
     * share, which belong to the package rather than to one group, so their own
     * diagnostics name the package and not a group.
     */
    private List<GeneratedFile> generateShared(CodeGenerator codeGenerator, String packageName) {
        try {
            List<GeneratedFile> shared = new ArrayList<>(codeGenerator.generateRows());

            shared.addAll(codeGenerator.generateEnums());

            return shared;
        } catch (RuntimeException e) {
            if (isDiagnostic(e)) {
                throw e;
            }

            throw internalError(
                "Internal error while generating the shared row records and enums of package '%s'"
                    .formatted(packageName),
                e
            );
        }
    }

    /** Everything the schema of one entry depends on. */
    private record SchemaInput(String namespace, List<SchemaFile> files) {
    }

    /**
     * Applies the schema files of one entry in order to that entry's schema, so
     * a table keeps the position of the file that declares it and a later file
     * alters what the earlier files left.
     *
     * <p>The entry's own modeled namespace is the schema model's from the start,
     * so every statement of every file of the entry, and every query analyzed
     * against it, resolves its names there.
     */
    private Schema parseSchema(Source source) {
        Schema schema = new Schema(source.namespace());

        for (SchemaFile schemaFile : source.schemaFiles()) {
            schema = parseSchemaFile(schema, schemaFile);
        }

        return schema;
    }

    private Schema parseSchemaFile(Schema schema, SchemaFile schemaFile) {
        try {
            return schemaParser.parse(schema, schemaFile.sql());
        } catch (RuntimeException e) {
            if (!isDiagnostic(e)) {
                throw internalError(
                    "Internal error while parsing schema source %s".formatted(schemaFile.path()),
                    e
                );
            }

            int line = e instanceof SchemaParseException failure
                ? failure.line()
                : 0;

            if (line == 0) {
                throw CompilationException.of(
                    located(
                        schemaFile.path(),
                        0,
                        "Invalid schema source %s: %s".formatted(schemaFile.path(), reason(e))
                    ),
                    e
                );
            }

            throw CompilationException.of(
                located(schemaFile.path(), line, "Invalid schema source: " + reason(e)),
                e
            );
        }
    }

    /**
     * Analyzes every query of one group against that group's schema, collecting
     * the diagnostic of every query the parser or the analyzer rejected in
     * header-line order, so the rejections of a header and of an analyzed query
     * interleave as the source states them.
     *
     * <p>The queries that compiled are then compared with each other over the
     * parameter groups they use, because one group name is one record of the
     * generated repository, and each conflict is the later query's rejection,
     * naming the earlier query and its line.
     *
     * <p>The returned group holds the queries that compiled, and is generated
     * only when no query of any entry was rejected.
     */
    private QueryGroupModel analyze(
        Source source,
        Schema schema,
        List<Diagnostic> diagnostics,
        Path configFile,
        BiFunction<Query, Schema, QueryModel> analysis
    ) {
        List<QueryModel> queries = new ArrayList<>(source.queries().size());
        List<Query> analyzed = new ArrayList<>(source.queries().size());
        List<Diagnostic> rejections = new ArrayList<>();

        for (QueryRejection rejection : source.rejections()) {
            rejections.add(
                located(
                    source.queriesPath(),
                    rejection.line(),
                    "Invalid query source: " + rejection.reason()
                )
            );
        }

        for (Query query : source.queries()) {
            try {
                queries.add(analysis.apply(query, schema));
                analyzed.add(query);
            } catch (RuntimeException e) {
                rejections.addAll(analysisRejections(source, query, e));
            } catch (StackOverflowError e) {
                rejections.add(
                    located(
                        source.queriesPath(),
                        query.line(),
                        "Invalid query '%s': the query, or a view it reads, is nested too deeply"
                            .formatted(query.name())
                    )
                );
            }
        }

        rejections.addAll(parameterGroupRejections(source, queries, analyzed));

        rejections.sort(Comparator.comparingInt(Diagnostic::line));

        diagnostics.addAll(rejections);

        return new QueryGroupModel(
            source.name(),
            List.copyOf(queries),
            schema.enums(),
            queriesPath(source, configFile)
        );
    }

    /**
     * Where one group's query source is defined, as its path relative to the
     * directory of the configuration file with {@code /} between its name
     * elements, so that the generated documentation names no absolute path and
     * is the same on every machine. A configuration file that is a filesystem
     * root has no directory to relativize against, so the source is unknown.
     */
    private String queriesPath(Source source, Path configFile) {
        Path baseDirectory = configFile.toAbsolutePath()
            .normalize()
            .getParent();

        if (baseDirectory == null) {
            return null;
        }

        return entry(
            baseDirectory.relativize(source.queriesPath().toAbsolutePath().normalize())
        );
    }

    /** One path, joining its name elements with {@code /}. */
    private String entry(Path path) {
        StringBuilder entry = new StringBuilder();

        for (Path name : path) {
            if (!entry.isEmpty()) {
                entry.append('/');
            }

            entry.append(name);
        }

        return entry.toString();
    }

    /**
     * The rejections the analyzed queries of one entry state about their
     * parameter groups, each located at the header line of the query whose use
     * conflicts, which is the later of the two.
     */
    private List<Diagnostic> parameterGroupRejections(
        Source source,
        List<QueryModel> queries,
        List<Query> analyzed
    ) {
        List<Diagnostic> rejections = new ArrayList<>();

        for (ParameterGroups.Conflict conflict : parameterGroups.conflicts(queries)) {
            Query query = analyzed.get(conflict.query());
            Query earlier = analyzed.get(conflict.earlierQuery());

            rejections.add(
                located(
                    source.queriesPath(),
                    query.line(),
                    "Invalid query '%s': %s"
                        .formatted(
                            query.name(),
                            conflict.reason(earlier.name(), earlier.line())
                        )
                )
            );
        }

        return rejections;
    }

    /**
     * The diagnostics of one rejected query, located at its header line, which
     * are one for each cast the query needs and one for every other failure. It
     * reports a parse or analysis failure in SQL terms and a failure sqlcj did
     * not foresee as that query's internal error. An unknown column carries the
     * range of its name too, and a syntax error that of the text PostgreSQL
     * stopped at.
     */
    private List<Diagnostic> analysisRejections(Source source, Query query, RuntimeException e) {
        if (!isDiagnostic(e)) {
            return List.of(
                located(
                    source.queriesPath(),
                    query.line(),
                    "Internal error while analyzing query '%s'%s"
                        .formatted(query.name(), INTERNAL_ERROR_SUFFIX)
                )
            );
        }

        List<String> reasons = e instanceof MissingTypesException missing
            ? missing.messages()
            : List.of(reason(e));

        return reasons.stream()
            .map(
                reason -> new Diagnostic(
                    source.queriesPath().toAbsolutePath(),
                    query.line(),
                    rejectedRange(query, e),
                    "Invalid query '%s': %s".formatted(query.name(), reason)
                )
            )
            .toList();
    }

    private SourceRange rejectedRange(Query query, RuntimeException e) {
        if (e instanceof UnknownColumnException unknown) {
            return range(query, unknown.start(), unknown.end());
        }

        return e instanceof SqlParseException rejected && rejected.end() > rejected.start()
            ? range(query, rejected.start(), rejected.end())
            : null;
    }

    /**
     * The range of the source file that two character offsets of one query's
     * SQL stand for, and {@code null} for a query that does not know where its
     * SQL begins. The SQL keeps the lines of its source, so only its first line
     * begins at another column there.
     */
    private SourceRange range(Query query, int start, int end) {
        if (query.sqlLine() == 0) {
            return null;
        }

        SourcePositions positions = new SourcePositions(query.sql());

        return new SourceRange(
            query.sqlLine() + positions.line(start) - 1,
            sourceColumn(query, positions, start),
            query.sqlLine() + positions.line(end) - 1,
            sourceColumn(query, positions, end)
        );
    }

    private int sourceColumn(Query query, SourcePositions positions, int offset) {
        int column = positions.column(offset);

        return positions.line(offset) == 1
            ? query.sqlColumn() + column - 1
            : column;
    }

    /**
     * One diagnostic of a source file without a range, which names the file by
     * its absolute path, and no line where {@code line} is {@code 0}.
     */
    private Diagnostic located(Path path, int line, String message) {
        return new Diagnostic(path.toAbsolutePath(), line, null, message);
    }

    /**
     * Generates one group, reporting a generation failure such as a repeated
     * repository method, or a row record that conflicts with the row of an
     * earlier group, with the group and its query source.
     */
    private GeneratedFile generateRepository(
        Source source,
        QueryGroupModel group,
        CodeGenerator codeGenerator
    ) {
        try {
            return codeGenerator.generate(group);
        } catch (RuntimeException e) {
            if (!isDiagnostic(e)) {
                throw internalError(
                    "Internal error while generating query group '%s' in %s"
                        .formatted(group.name(), source.queriesPath()),
                    e
                );
            }

            if (e instanceof QueryNameException name) {
                int line = group.queries().stream()
                    .filter(query -> query.name().equals(name.queryName()))
                    .findFirst()
                    .map(QueryModel::line)
                    .orElse(0);

                if (line > 0) {
                    throw CompilationException.of(
                        located(
                            source.queriesPath(),
                            line,
                            "Invalid query group '%s': %s".formatted(group.name(), reason(e))
                        ),
                        e
                    );
                }
            }

            throw new CompilationException(
                "Invalid query group '%s' in %s: %s"
                    .formatted(group.name(), source.queriesPath(), reason(e)),
                e
            );
        }
    }

    /**
     * Reports whether a failure of one compilation step is a diagnostic of a
     * compiled input, which sqlcj states in SQL terms.
     *
     * <p>The schema parser, the SQL parser, the configuration, the compiler
     * itself, an unknown column, and a missing type have exceptions of their own, and the schema
     * parser, the analyzer, and the generator state a diagnostic by convention
     * as an unsupported operation or an illegal argument that carries a message.
     * Every other exception, including a subclass such as
     * {@link NumberFormatException} and an exception of that convention's types
     * without a message, is a failure sqlcj did not foresee.
     */
    private boolean isDiagnostic(RuntimeException e) {
        if (
            e instanceof SqlParseException
                || e instanceof SchemaParseException
                || e instanceof ConfigurationException
                || e instanceof CompilationException
                || e instanceof UnknownColumnException
                || e instanceof MissingTypesException
                || e instanceof QueryNameException
        ) {
            return true;
        }

        boolean convention = e.getClass() == UnsupportedOperationException.class
            || e.getClass() == IllegalArgumentException.class;

        return convention && e.getMessage() != null && !e.getMessage().isBlank();
    }

    /**
     * Reports an unexpected failure of one compilation step as one line that
     * names the step's own input and asks for a report, and carries neither the
     * message nor the class of the failure, which describes no compiled input.
     * The failure itself stays as the cause.
     */
    private CompilationException internalError(String step, RuntimeException e) {
        return new CompilationException(step + INTERNAL_ERROR_SUFFIX, e);
    }

    /** Uses the first message line so a diagnostic stays focused. */
    private String reason(RuntimeException e) {
        String message = e.getMessage();

        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }

        return message.lines()
            .findFirst()
            .orElse(message)
            .trim();
    }

    /**
     * Rejects a generated path that repeats, or differs only by case from, an
     * already generated path before any file is written.
     */
    private void checkGeneratedPath(
        Source source,
        GeneratedFile file,
        Map<String, GeneratedRepository> generatedRepositories
    ) {
        String portabilityKey = file.path()
            .toString()
            .toLowerCase(Locale.ROOT);

        GeneratedRepository generated = generatedRepositories.get(portabilityKey);

        if (generated == null) {
            generatedRepositories.put(
                portabilityKey,
                new GeneratedRepository(source.name(), file.path())
            );

            return;
        }

        if (generated.path().equals(file.path())) {
            throw new CompilationException(
                "Duplicate generated file for repositories '%s' and '%s': %s"
                    .formatted(generated.groupName(), source.name(), file.path())
            );
        }

        throw new CompilationException(
            "Generated file paths for repositories '%s' and '%s' differ only by case: %s and %s"
                .formatted(
                    generated.groupName(),
                    source.name(),
                    generated.path(),
                    file.path()
                )
        );
    }

    private void write(GeneratedFile file, Path outputDirectory) {
        try {
            generatedFileWriter.write(file, outputDirectory);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private Optional<byte[]> existing(GeneratedFile file, Path outputDirectory) {
        try {
            return generatedFileWriter.existing(file, outputDirectory);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private boolean isReplaceable(GeneratedFile file, Path outputDirectory) {
        try {
            return generatedFileWriter.isReplaceable(file, outputDirectory);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private Optional<GeneratedOutputManifest.Contents> readManifest(
        Path outputDirectory,
        String packageName
    ) {
        try {
            return generatedOutputManifest.read(outputDirectory, packageName);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private List<GeneratedOutputManifest.Abandoned> findAbandoned(
        Path outputDirectory,
        String configuration,
        Set<String> generatedPackages
    ) {
        try {
            return generatedOutputManifest.findAbandoned(
                outputDirectory,
                configuration,
                generatedPackages
            );
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private void deleteManifest(GeneratedOutputManifest.Abandoned manifest) {
        try {
            generatedOutputManifest.delete(manifest);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private List<Path> findStale(
        Path outputDirectory,
        List<String> previousEntries,
        List<Path> generatedPaths
    ) {
        try {
            return generatedOutputManifest.findStale(outputDirectory, previousEntries, generatedPaths);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private void deleteStale(
        Path outputDirectory,
        List<String> previousEntries,
        List<Path> generatedPaths
    ) {
        try {
            generatedOutputManifest.deleteStale(outputDirectory, previousEntries, generatedPaths);
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    private void writeManifest(
        Path outputDirectory,
        String packageName,
        String configuration,
        List<Path> generatedPaths
    ) {
        try {
            generatedOutputManifest.write(
                outputDirectory,
                packageName,
                configuration,
                generatedPaths
            );
        } catch (IOException e) {
            throw new CompilationException(e.getMessage(), e);
        }
    }

    /**
     * How one compilation run parses and analyzes its queries, which the run's
     * own SQL parser reads, so that one parser serves every query and every
     * view query of the run.
     */
    @FunctionalInterface
    interface QueryAnalysis {

        /**
         * The analysis of one run's queries, each against its group's schema,
         * read through {@code sqlParser}.
         */
        BiFunction<Query, Schema, QueryModel> of(SqlParser sqlParser);
    }

    /**
     * What one run is about to write: the files of each package, the entries
     * the previous manifests list, and the manifests of the packages no longer
     * generated.
     */
    private record Output(
        Path directory,
        String configuration,
        Map<String, List<GeneratedFile>> packages,
        List<String> previousEntries,
        List<GeneratedOutputManifest.Abandoned> abandoned
    ) {

        List<GeneratedFile> files() {
            return SqlcjCompiler.files(packages);
        }
    }

    private record GeneratedRepository(String groupName, Path path) {
    }
}
