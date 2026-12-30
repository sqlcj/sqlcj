package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.PgParserException;
import org.sqlcj.pgparser.nodes.AlterEnumStmt;
import org.sqlcj.pgparser.nodes.AlterObjectSchemaStmt;
import org.sqlcj.pgparser.nodes.AlterTableStmt;
import org.sqlcj.pgparser.nodes.CreateDomainStmt;
import org.sqlcj.pgparser.nodes.CreateEnumStmt;
import org.sqlcj.pgparser.nodes.CreateForeignTableStmt;
import org.sqlcj.pgparser.nodes.CreateStmt;
import org.sqlcj.pgparser.nodes.CreateTableAsStmt;
import org.sqlcj.pgparser.nodes.DropStmt;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ObjectType;
import org.sqlcj.pgparser.nodes.RawStmt;
import org.sqlcj.pgparser.nodes.RenameStmt;
import org.sqlcj.pgparser.nodes.ViewStmt;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;
import org.sqlcj.sql.SyntaxReason;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class DdlSchemaParser implements SchemaParser {

    /**
     * The words PostgreSQL allows between the verb and {@code TABLE} of a table
     * statement.
     */
    private static final Set<String> TABLE_MODIFIERS = Set.of(
        "GLOBAL",
        "LOCAL",
        "TEMP",
        "TEMPORARY",
        "UNLOGGED",
        "FOREIGN"
    );

    /** Resolves the type a column declaration states. */
    final ColumnTypeMapping columnTypeMapping = new ColumnTypeMapping();

    /** Records the views and materialized views a schema source states. */
    final ViewParser viewParser = new ViewParser(this);

    /** Applies the enum type and domain statements of a schema source. */
    final EnumAndDomainParser enumAndDomainParser = new EnumAndDomainParser(this);

    /** Applies one {@code CREATE TABLE} and parses the table it states. */
    final CreateTableParser createTableParser = new CreateTableParser(this);

    /** Applies the {@code ALTER TABLE} and {@code DROP TABLE} statements. */
    final AlterTableParser alterTableParser = new AlterTableParser(this);

    /** The helpers the statement classes of the package share. */
    final SchemaParserSupport support = new SchemaParserSupport();

    /**
     * Applies one schema source to the schema the sources before it left, in
     * the one namespace that schema models, which the returned schema keeps.
     *
     * <p>One parser of PostgreSQL's grammar reads the whole source and is closed
     * after its last statement, so no parser and no thread of the library
     * outlives a source.
     */
    @Override
    public Schema parse(Schema schema, String sql) {
        List<Table> tables = new ArrayList<>(schema.tables());
        List<EnumType> enums = new ArrayList<>(schema.enums());
        List<DomainType> domains = new ArrayList<>(schema.domains());
        List<View> views = new ArrayList<>(schema.views());
        UnmodeledNames unmodeled = new UnmodeledNames(schema, support);

        SchemaNamespace namespace = new SchemaNamespace(schema.namespace());
        TemporaryTables temporary = new TemporaryTables();

        try (PgParser parser = new PgParser()) {
            for (SourceStatement statement : SchemaSourceSplitter.split(parser, sql)) {
                try {
                    apply(
                        parser,
                        statement,
                        tables,
                        enums,
                        domains,
                        views,
                        unmodeled,
                        temporary,
                        namespace
                    );
                } catch (SchemaParseException failure) {
                    throw failure.line() > 0
                        ? failure
                        : new SchemaParseException(failure.getMessage(), statement.line(), failure);
                }
            }
        }

        return new Schema(
            tables,
            enums,
            domains,
            views,
            schema.namespace(),
            Map.of(),
            unmodeled.relations(),
            unmodeled.functions()
        );
    }

    /**
     * Parses one statement of a schema source alone with PostgreSQL's grammar
     * and applies it from its tree, so that a statement PostgreSQL cannot read
     * fails only itself.
     *
     * <p>A statement PostgreSQL rejects is ignored unless it opens as table,
     * type, or domain DDL, which may change what the schema models; such a
     * statement is ignored as well when it names its own object in a schema
     * sqlcj does not model. Every other rejected statement fails with
     * PostgreSQL's own reason at the position in the file PostgreSQL stopped at.
     *
     * <p>A statement that creates a table named by a variable alone, or adds
     * constraints to one, is ignored before it is parsed at all; see
     * {@link #namesAVariableTable(List)}.
     */
    private void apply(
        PgParser parser,
        SourceStatement statement,
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        UnmodeledNames unmodeled,
        TemporaryTables temporary,
        SchemaNamespace namespace
    ) {
        if (namesAVariableTable(statement.tokens())) {
            return;
        }

        List<RawStmt> parsed;

        try {
            parsed = parser.parse(statement.sql()).stmts();
        } catch (PgParserException failure) {
            String opening = ddlOpening(statement.tokens());

            if (opening == null || namesAnotherSchema(opening, statement.tokens(), namespace)) {
                return;
            }

            throw syntaxFailure(statement, failure);
        }

        WrittenText written = new WrittenText(statement);

        for (RawStmt raw : parsed) {
            if (raw.stmt() != null) {
                unmodeled.record(raw.stmt(), tables, views, namespace);

                if (!temporary.apply(raw.stmt())) {
                    apply(
                        raw.stmt(),
                        statement,
                        written,
                        tables,
                        enums,
                        domains,
                        views,
                        unmodeled,
                        temporary,
                        namespace
                    );
                }
            }
        }
    }

    /**
     * The failure of a statement PostgreSQL rejected, stating PostgreSQL's own
     * reason at the line and column of the file its cursor position names. A
     * failure PostgreSQL gives no position for is reported at the statement's
     * own line, with no column.
     */
    private SchemaParseException syntaxFailure(
        SourceStatement statement,
        PgParserException failure
    ) {
        if (failure.cursorPosition() <= 0) {
            return new SchemaParseException(SyntaxReason.of(failure), statement.line(), failure);
        }

        return new SchemaParseException(
            SyntaxReason.at(failure, statement.columnOf(failure.cursorPosition())),
            statement.lineOf(failure.cursorPosition()),
            failure
        );
    }

    /**
     * Applies one statement of a schema source from its own parse tree.
     *
     * <p>Only the statements sqlcj models are applied: {@code CREATE TABLE},
     * {@code ALTER TABLE}, {@code DROP TABLE},
     * {@code CREATE TYPE ... AS ENUM}, the {@code ALTER TYPE} actions,
     * {@code CREATE DOMAIN}, {@code DROP DOMAIN}, the renames and the schema
     * moves of either, and the views and materialized views of the modeled
     * namespace. Every other statement a schema source may record is ignored
     * and is not resolved against the schema at all.
     *
     * <p>A statement whose own table or type stands in a schema sqlcj does not
     * model is ignored the same way, before anything it names is resolved; see
     * {@link SchemaNamespace}. {@code DROP TABLE} and {@code DROP DOMAIN} are
     * the statements that carry on, skipping such a name among their names.
     *
     * <p>A {@code CREATE FOREIGN TABLE} states its columns as a
     * {@code CREATE TABLE} does and is modeled from them, and a
     * {@code DROP FOREIGN TABLE} removes such a table as a {@code DROP TABLE}
     * does, while an {@code ALTER TABLE} of a foreign table is rejected, because
     * sqlcj does not model what its actions would change. An {@code ALTER TABLE}
     * of any other relation, such as a view, a sequence, or the attribute
     * actions of a composite type, is ignored.
     */
    private void apply(
        Node node,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        UnmodeledNames unmodeled,
        TemporaryTables temporary,
        SchemaNamespace namespace
    ) {
        if (node instanceof CreateStmt create) {
            createTableParser.applyCreateTable(
                create,
                statement,
                written,
                enums,
                domains,
                tables,
                temporary,
                namespace
            );
        } else if (node instanceof AlterTableStmt alter) {
            applyAlterTable(alter, statement, written, enums, domains, tables, views, unmodeled, namespace);
        } else if (node instanceof DropStmt drop) {
            applyDrop(drop, written, tables, domains, views, temporary, namespace);
        } else if (node instanceof RenameStmt rename) {
            applyRename(rename, statement, written, enums, domains, tables, views, namespace);
        } else if (node instanceof AlterObjectSchemaStmt move) {
            applyMoveToSchema(move, statement, written, tables, enums, namespace);
        } else if (node instanceof CreateEnumStmt createEnum) {
            enumAndDomainParser.applyCreateEnumType(createEnum, written, enums, domains, namespace);
        } else if (node instanceof AlterEnumStmt alterEnum) {
            enumAndDomainParser.applyAlterEnum(alterEnum, written, enums, namespace);
        } else if (node instanceof CreateDomainStmt createDomain) {
            enumAndDomainParser.applyCreateDomain(createDomain, written, enums, domains, namespace);
        } else if (node instanceof ViewStmt view) {
            viewParser.applyCreateView(view, statement, written, tables, enums, domains, views, namespace);
        } else if (node instanceof CreateTableAsStmt createAs) {
            applyCreateTableAs(createAs, statement, written, tables, enums, domains, views, namespace);
        } else if (node instanceof CreateForeignTableStmt foreign && foreign.baseStmt() != null) {
            createTableParser.applyCreateTable(
                foreign.baseStmt(),
                statement,
                written,
                enums,
                domains,
                tables,
                temporary,
                namespace
            );
        }
    }

    /**
     * Applies one {@code ALTER TABLE} of a table, and ignores one of any other
     * relation except a foreign table, whose columns sqlcj cannot determine. A
     * view or a sequence the statement calls a table is ignored as well; see
     * {@link AlterTableParser#applyAlterTable}.
     */
    private void applyAlterTable(
        AlterTableStmt alter,
        SourceStatement statement,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        List<View> views,
        UnmodeledNames unmodeled,
        SchemaNamespace namespace
    ) {
        if (alter.objtype() == ObjectType.OBJECT_FOREIGN_TABLE) {
            throw support.unsupportedOpening("ALTER FOREIGN TABLE", statement.line());
        }

        if (alter.objtype() != ObjectType.OBJECT_TABLE || alter.relation() == null) {
            return;
        }

        if (support.isModeled(alter.relation(), namespace)) {
            alterTableParser.applyAlterTable(
                alter,
                written,
                enums,
                domains,
                tables,
                views,
                unmodeled,
                namespace
            );
        }
    }

    /**
     * Applies the one {@code DROP} statement of each object sqlcj models: the
     * tables, a foreign table included, the domains, and the recorded views and
     * materialized views. Every other {@code DROP}, {@code DROP TYPE} included,
     * is ignored.
     *
     * <p>A {@code DROP FOREIGN TABLE} removes a modeled table exactly as a
     * {@code DROP TABLE} does, because it is the inverse of the
     * {@code CREATE FOREIGN TABLE} the table was modeled from.
     */
    private void applyDrop(
        DropStmt drop,
        WrittenText written,
        List<Table> tables,
        List<DomainType> domains,
        List<View> views,
        TemporaryTables temporary,
        SchemaNamespace namespace
    ) {
        switch (drop.removeType()) {
            case OBJECT_TABLE, OBJECT_FOREIGN_TABLE ->
                alterTableParser.applyDropTable(drop, written, tables, temporary, namespace);
            case OBJECT_DOMAIN -> enumAndDomainParser.applyDropDomain(drop, domains, namespace);
            case OBJECT_VIEW, OBJECT_MATVIEW -> viewParser.applyDropView(drop, views, namespace);
            default -> {
            }
        }
    }

    /**
     * Applies the one {@code RENAME} of each object sqlcj models: a table, a
     * column of a table, and a type, which is an enum type or a domain.
     * {@code ALTER TYPE} and {@code ALTER DOMAIN} rename either alike. Every
     * other rename, a constraint's and a composite type's attribute included,
     * is ignored.
     *
     * <p>The new name comes from the statement's last token, because the tree
     * reports only the name PostgreSQL would store for it.
     */
    private void applyRename(
        RenameStmt rename,
        SourceStatement statement,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        List<View> views,
        SchemaNamespace namespace
    ) {
        String newName = support.unquote(written.lastName());

        if (newName == null) {
            return;
        }

        switch (rename.renameType()) {
            case OBJECT_TABLE -> {
                if (rename.relation() != null && support.isModeled(rename.relation(), namespace)) {
                    alterTableParser.renameTable(rename, newName, written, tables, namespace);
                }
            }
            case OBJECT_COLUMN -> {
                if (
                    rename.relationType() == ObjectType.OBJECT_TABLE
                        && rename.relation() != null
                        && support.isModeled(rename.relation(), namespace)
                ) {
                    alterTableParser.renameColumn(rename, written, tables, namespace);
                }
            }
            case OBJECT_TYPE, OBJECT_DOMAIN -> enumAndDomainParser.renameType(
                rename,
                newName,
                enums,
                domains,
                tables,
                views,
                namespace
            );
            default -> {
            }
        }
    }

    /**
     * Applies the one {@code SET SCHEMA} of each object sqlcj models: a table,
     * which leaves the modeled namespace, and a type, whose move is rejected
     * because its columns would keep the type in a namespace sqlcj does not
     * model.
     */
    private void applyMoveToSchema(
        AlterObjectSchemaStmt move,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        List<EnumType> enums,
        SchemaNamespace namespace
    ) {
        switch (move.objectType()) {
            case OBJECT_TABLE -> {
                if (move.relation() != null && support.isModeled(move.relation(), namespace)) {
                    alterTableParser.moveTableToSchema(move, statement, written, tables, namespace);
                }
            }
            case OBJECT_TYPE, OBJECT_DOMAIN -> enumAndDomainParser.moveTypeToSchema(
                move,
                statement,
                written,
                enums,
                namespace
            );
            default -> {
            }
        }
    }

    /**
     * Applies the one {@code CREATE ... AS SELECT} sqlcj records, a materialized
     * view, and rejects a {@code CREATE TABLE AS SELECT}, whose columns stand
     * nowhere in the schema source. Every other form, {@code SELECT INTO}
     * included, is ignored, and so is one that creates a temporary table; see
     * {@link TemporaryTables}.
     */
    private void applyCreateTableAs(
        CreateTableAsStmt createAs,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        SchemaNamespace namespace
    ) {
        if (createAs.objtype() == ObjectType.OBJECT_MATVIEW) {
            viewParser.applyCreateMaterializedView(
                createAs,
                statement,
                written,
                tables,
                enums,
                domains,
                views,
                namespace
            );

            return;
        }

        if (
            createAs.objtype() == ObjectType.OBJECT_TABLE
                && !createAs.isSelectInto()
                && createAs.into() != null
                && createAs.into().rel() != null
                && support.isModeled(createAs.into().rel(), namespace)
        ) {
            throw support.unsupportedCreateTableClause("AS SELECT", statement.line());
        }
    }

    /**
     * Reports whether a statement PostgreSQL rejected names its own object in a
     * schema sqlcj does not model, which is decided from the statement's tokens
     * alone: the qualifier before the dot of the name that follows the opening
     * words, the optional {@code IF [NOT] EXISTS}, and the optional
     * {@code ONLY}. Such a statement cannot change what the schema models and
     * is ignored, like a readable statement of the same name.
     *
     * <p>{@code DROP} is excluded, because it may name a modeled object beside
     * one of another schema.
     */
    boolean namesAnotherSchema(
        String opening,
        List<String> tokens,
        SchemaNamespace namespace
    ) {
        if (opening.startsWith("DROP")) {
            return false;
        }

        int index = opening.split(" ").length;

        if (support.statesWords(tokens, index, "IF", "NOT", "EXISTS")) {
            index += 3;
        } else if (support.statesWords(tokens, index, "IF", "EXISTS")) {
            index += 2;
        }

        if (support.statesWords(tokens, index, "ONLY")) {
            index++;
        }

        return support.statesWords(tokens, index + 1, ".")
            && !namespace.isModeled(tokens.get(index));
    }

    /**
     * The actions of one statement, split at the commas that stand outside
     * parentheses, so a comma of a column or parameter list belongs to its
     * action.
     */
    private List<List<String>> topLevelActions(List<String> tokens) {
        List<List<String>> actions = new ArrayList<>();
        List<String> action = new ArrayList<>();
        int depth = 0;

        for (String token : tokens) {
            if ("(".equals(token)) {
                depth++;
            } else if (")".equals(token)) {
                depth--;
            } else if (",".equals(token) && depth == 0) {
                actions.add(action);
                action = new ArrayList<>();

                continue;
            }

            action.add(token);
        }

        actions.add(action);

        return actions;
    }

    /**
     * Reports whether a statement names its table by a variable alone, which
     * is decided from the statement's tokens alone, before the statement is
     * parsed: a {@code CREATE TABLE [IF NOT EXISTS] ${name} (}, or an
     * {@code ALTER TABLE [IF EXISTS] [ONLY] ${name}} whose every top-level
     * action adds a constraint. A variable is the token {@code $}, then an
     * opening brace, then one or more tokens, then the first closing brace, as
     * PostgreSQL's scanner reads the name MyBatis Migrations substitutes. The
     * words are compared case-insensitively, as PostgreSQL reads them.
     *
     * <p>Both statements are ignored, because such a table is named nowhere
     * else in a schema source and neither statement can change a modeled
     * column. They are the two statements of the changelog script
     * {@code migrate init} writes, which without this rule does not load at
     * all: PostgreSQL rejects both of them, and the rule must therefore be
     * decided before the statement is parsed.
     */
    private boolean namesAVariableTable(List<String> tokens) {
        boolean creates = support.statesWords(tokens, 0, "CREATE", "TABLE");
        int index = 2;

        if (creates) {
            if (support.statesWords(tokens, index, "IF", "NOT", "EXISTS")) {
                index += 3;
            }
        } else if (support.statesWords(tokens, 0, "ALTER", "TABLE")) {
            if (support.statesWords(tokens, index, "IF", "EXISTS")) {
                index += 2;
            }

            if (support.statesWords(tokens, index, "ONLY")) {
                index++;
            }
        } else {
            return false;
        }

        if (!support.statesWords(tokens, index, "$", "{")) {
            return false;
        }

        int name = index + 2;
        int close = name;

        while (close < tokens.size() && !"}".equals(tokens.get(close))) {
            close++;
        }

        if (close == name || close == tokens.size()) {
            return false;
        }

        index = close + 1;

        if (creates) {
            return support.statesWords(tokens, index, "(");
        }

        return topLevelActions(tokens.subList(index, tokens.size())).stream()
            .allMatch(action -> support.statesWords(action, 0, "ADD") && addsIgnoredConstraint(action));
    }

    /**
     * Reports whether one action of an {@code ALTER TABLE} adds a constraint,
     * which is what the changelog script's own {@code ALTER TABLE} does.
     */
    private boolean addsIgnoredConstraint(List<String> action) {
        if (support.statesWords(action, 1, "CONSTRAINT")) {
            return action.size() > 2;
        }

        return support.statesWords(action, 1, "CHECK")
            || support.statesWords(action, 1, "UNIQUE")
            || support.statesWords(action, 1, "EXCLUDE")
            || support.statesWords(action, 1, "PRIMARY", "KEY")
            || support.statesWords(action, 1, "FOREIGN", "KEY");
    }

    /**
     * The table, type, or domain DDL opening that {@code words} begin with, in
     * upper case and separated by single spaces, or {@code null} when they begin
     * with anything else. The words are compared case-insensitively, as
     * PostgreSQL reads them.
     *
     * <p>A table opening is {@code CREATE}, {@code ALTER}, or {@code DROP}, then
     * any of PostgreSQL's table modifiers, then {@code TABLE}. A type opening is
     * {@code CREATE} or {@code ALTER}, then {@code TYPE}, and a domain opening
     * any of the three verbs then {@code DOMAIN}. A statement PostgreSQL rejects
     * is ignored unless it opens this way, because such a statement may change
     * the tables, the enum types, or the domains the schema models.
     */
    private String ddlOpening(List<String> words) {
        if (words.isEmpty()) {
            return null;
        }

        String verb = support.upperCase(words.get(0));

        if (!"CREATE".equals(verb) && !"ALTER".equals(verb) && !"DROP".equals(verb)) {
            return null;
        }

        if (words.size() > 1) {
            String object = support.upperCase(words.get(1));

            if ("DOMAIN".equals(object) || (!"DROP".equals(verb) && "TYPE".equals(object))) {
                return verb + " " + object;
            }
        }

        int index = 1;

        while (index < words.size() && TABLE_MODIFIERS.contains(support.upperCase(words.get(index)))) {
            index++;
        }

        if (index >= words.size() || !"TABLE".equals(support.upperCase(words.get(index)))) {
            return null;
        }

        return String.join(
            " ",
            words.subList(0, index + 1).stream()
                .map(support::upperCase)
                .toList()
        );
    }
}
