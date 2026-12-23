package org.sqlcj.schema.parser;

import org.sqlcj.diagnostic.Suggestions;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Table;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The helpers the statement classes of the package share: the word matching a
 * statement is classified by, the names one {@code DROP} and one declaration
 * state, the column with a stated nullability, the lookups of a table,
 * column, or enum type, and the diagnostics a rejected statement carries.
 */
final class SchemaParserSupport {

    /**
     * Reports whether the tokens from {@code index} on are {@code words},
     * compared case-insensitively. A list the parser did not state at all states
     * no words.
     */
    boolean statesWords(List<String> tokens, int index, String... words) {
        if (tokens == null || index + words.length > tokens.size()) {
            return false;
        }

        for (int i = 0; i < words.length; i++) {
            if (!words[i].equalsIgnoreCase(tokens.get(index + i))) {
                return false;
            }
        }

        return true;
    }

    String upperCase(String word) {
        return word.toUpperCase(Locale.ROOT);
    }

    /** One written name without its SQL identifier delimiters. */
    String unquote(String writtenName) {
        if (
            writtenName == null
                || writtenName.length() < 2
                || writtenName.charAt(0) != '"'
                || writtenName.charAt(writtenName.length() - 1) != '"'
        ) {
            return writtenName;
        }

        return writtenName
            .substring(1, writtenName.length() - 1)
            .replace("\"\"", "\"");
    }

    /**
     * The schema qualifier one relation of a parse tree states, or {@code null}
     * where it states none, which PostgreSQL reports as the empty name.
     */
    String declaredSchema(RangeVar relation) {
        String schemaName = relation.schemaname();

        return schemaName == null || schemaName.isEmpty()
            ? null
            : schemaName;
    }

    /** Reports whether sqlcj models the schema one relation stands in. */
    boolean isModeled(RangeVar relation, SchemaNamespace namespace) {
        return namespace.isModeled(declaredSchema(relation));
    }

    /**
     * The name a diagnostic states for the table one statement names, as the
     * statement writes it: its own name, qualified with its schema when sqlcj
     * does not model that schema, each part without its SQL identifier
     * delimiters. The stored name stands in where the tokens state no name.
     */
    String declaredName(WrittenText written, RangeVar relation, SchemaNamespace namespace) {
        List<String> parts = written.nameParts(written.tokenAt(relation.location()));

        if (parts == null || parts.isEmpty()) {
            return isModeled(relation, namespace)
                ? relation.relname()
                : declaredSchema(relation) + "." + relation.relname();
        }

        return isModeled(relation, namespace)
            ? parts.get(parts.size() - 1)
            : String.join(".", parts);
    }

    /**
     * The written name one relation of a parse tree was declared under, read
     * from its own token because the tree reports only the name PostgreSQL
     * stores, or that stored name where the tokens state no name.
     */
    String writtenName(WrittenText written, RangeVar relation, SchemaNamespace namespace) {
        String declaredName = written.name(written.tokenAt(relation.location()));
        String modeledName = declaredName == null
            ? null
            : namespace.modeledTypeName(declaredName);

        return modeledName == null
            ? relation.relname()
            : modeledName;
    }

    /**
     * The modeled name one list of name parts of a parse tree states, which is
     * how PostgreSQL reports the name of a type, a domain, or a dropped object,
     * or {@code null} when the name stands in a schema sqlcj does not model or
     * states more parts than a schema and a name.
     */
    String modeledName(Object name, SchemaNamespace namespace) {
        List<String> parts = nameParts(name);

        if (parts.size() == 1) {
            return parts.get(0);
        }

        return parts.size() == 2 && namespace.isModeled(parts.get(0))
            ? parts.get(1)
            : null;
    }

    /** The parts of one name of a parse tree, in order. */
    private List<String> nameParts(Object name) {
        List<?> items;

        if (name instanceof NodeList list) {
            items = list.items();
        } else if (name instanceof TypeName type) {
            items = type.names();
        } else if (name instanceof List<?> list) {
            items = list;
        } else {
            return List.of();
        }

        List<String> parts = new ArrayList<>();

        for (Object item : items) {
            if (item instanceof StringValue value) {
                parts.add(value.sval());
            }
        }

        return parts;
    }

    /** The same column with the stated nullability. */
    Column withNullability(Column column, boolean nullable) {
        return new Column(
            column.name(),
            column.type(),
            nullable,
            column.unsupportedType(),
            column.enumType(),
            column.array(),
            column.blankPadded(),
            column.sqlName(),
            column.domain(),
            column.override()
        );
    }

    /**
     * Table and column names are matched case-insensitively, as query analysis
     * looks them up.
     */
    int indexOfTable(List<Table> tables, String tableName) {
        for (int i = 0; i < tables.size(); i++) {
            if (tables.get(i).name().equalsIgnoreCase(tableName)) {
                return i;
            }
        }

        return -1;
    }

    /**
     * The position of the table one statement names beside the table it
     * creates or alters, the source of a {@code LIKE} or {@code PARTITION OF}
     * and the partition of {@code ATTACH} or {@code DETACH PARTITION}, or
     * {@code -1} when sqlcj does not model it.
     *
     * <p>A query group models one namespace, so an unqualified name and a name
     * qualified with the modeled schema are the same table, and a name
     * qualified with any other schema names a table sqlcj leaves unmodeled
     * rather than the modeled table of the same unqualified name; see
     * {@link SchemaNamespace}.
     */
    int indexOfReferencedTable(
        List<Table> tables,
        RangeVar referenced,
        SchemaNamespace namespace
    ) {
        if (!isModeled(referenced, namespace)) {
            return -1;
        }

        return indexOfTable(tables, referenced.relname());
    }

    /** Enum type names are matched case-insensitively, as a column names them. */
    int indexOfEnum(List<EnumType> enums, String typeName) {
        for (int i = 0; i < enums.size(); i++) {
            if (enums.get(i).name().equalsIgnoreCase(typeName)) {
                return i;
            }
        }

        return -1;
    }

    int indexOfColumn(List<Column> columns, String columnName) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equalsIgnoreCase(columnName)) {
                return i;
            }
        }

        return -1;
    }

    /**
     * The rejection of a statement that names a table sqlcj does not model,
     * which suggests the modeled table closest to the written name, compared
     * with the tables modeled so far in declaration order.
     */
    IllegalArgumentException tableNotFound(String tableName, List<Table> tables) {
        String suggestion = Suggestions.closest(tableName, tableNames(tables))
            .map(closest -> ". Did you mean '" + closest + "'?")
            .orElse("");

        return new IllegalArgumentException(
            "Table not found in schema: " + tableName + suggestion
        );
    }

    /** The modeled tables, in declaration order. */
    private List<String> tableNames(List<Table> tables) {
        return tables.stream()
            .map(Table::name)
            .toList();
    }

    IllegalArgumentException tableAlreadyExists(String tableName) {
        return new IllegalArgumentException("Table already exists in schema: " + tableName);
    }

    IllegalArgumentException columnNotFound(String tableName, String columnName) {
        return new IllegalArgumentException(
            "Column not found in table %s: %s".formatted(tableName, columnName)
        );
    }

    IllegalArgumentException columnAlreadyExists(String tableName, String columnName) {
        return new IllegalArgumentException(
            "Column already exists in table %s: %s".formatted(tableName, columnName)
        );
    }

    IllegalArgumentException typeNotFound(String typeName) {
        return new IllegalArgumentException("Type not found in schema: " + typeName);
    }

    IllegalArgumentException labelNotFound(String typeName, String label) {
        return new IllegalArgumentException(
            "Label not found in type %s: %s".formatted(typeName, label)
        );
    }

    IllegalArgumentException labelAlreadyExists(String typeName, String label) {
        return new IllegalArgumentException(
            "Label already exists in type %s: %s".formatted(typeName, label)
        );
    }

    /**
     * The failure of one rejected {@code ALTER TABLE} action, quoting the action
     * as the statement writes it, with its whitespace runs written as one space.
     */
    SchemaParseException unsupportedAlterTableAction(int line, String action) {
        return new SchemaParseException(
            "Unsupported ALTER TABLE action: " + action,
            line,
            null
        );
    }

    /** The failure of one rejected {@code ALTER TYPE} action, naming the action. */
    SchemaParseException unsupportedAlterTypeAction(String action, int line) {
        return new SchemaParseException(
            "Unsupported ALTER TYPE action: " + action,
            line,
            null
        );
    }

    SchemaParseException unsupportedOpening(String opening, int line) {
        return new SchemaParseException(
            "Unsupported schema statement: " + opening,
            line,
            null
        );
    }

    /**
     * The failure of one rejected {@code CREATE TABLE} clause, naming the
     * clause.
     */
    SchemaParseException unsupportedCreateTableClause(String clause, int line) {
        return new SchemaParseException(
            "Unsupported CREATE TABLE clause: " + clause,
            line,
            null
        );
    }
}
