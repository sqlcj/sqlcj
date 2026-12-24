package org.sqlcj.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * One query level of the names check: the sources a name resolves against
 * there, the {@code WITH} items in scope, and the level around it, which is
 * {@code null} for the outermost.
 */
record NameScope(List<Relation> sources, NameScope outer, List<WithItem> withItems) {

    /** The same level with other sources. */
    NameScope of(List<Relation> visible) {
        return new NameScope(visible, outer, withItems);
    }

    /** The exposed names of every level, from the innermost outward. */
    List<String> sourceNames() {
        List<String> names = new ArrayList<>();

        for (NameScope level = this; level != null; level = level.outer) {
            level.sources.stream()
                .filter(source -> source.name() != null)
                .forEach(source -> names.add(source.name()));
        }

        return names;
    }

    /** The column names of every level, from the innermost outward. */
    List<String> columnNames() {
        List<String> names = new ArrayList<>();

        for (NameScope level = this; level != null; level = level.outer) {
            level.sources.forEach(source -> names.addAll(source.columnNames()));
        }

        return names;
    }

    /**
     * The sources the innermost level with a match holds for one qualifier. An
     * exact match at any level comes before one that differs in letter case,
     * because PostgreSQL knows only the exact one.
     */
    List<Relation> named(String schema, String name) {
        List<Relation> exact = first(source -> source.answers(schema) && name.equals(source.stored()));

        return exact.isEmpty()
            ? first(source -> source.answers(schema) && name.equalsIgnoreCase(source.stored()))
            : exact;
    }

    private List<Relation> first(Predicate<Relation> match) {
        for (NameScope level = this; level != null; level = level.outer) {
            List<Relation> matches = level.sources.stream().filter(match).toList();

            if (!matches.isEmpty()) {
                return matches;
            }
        }

        return List.of();
    }

    /**
     * One column of a source. The same instance stands for the same column
     * wherever a join passes it on, so two references read one column exactly
     * where they reach one instance.
     *
     * @param name   the name a diagnostic writes
     * @param stored the name PostgreSQL stores
     * @param source the exposed name of the source it belongs to, and
     *               {@code null} for a column a join merged from both its sides
     * @param mapped whether sqlcj maps its type, so that it is no array of rows
     */
    record NamedColumn(String name, String stored, String source, boolean mapped) {

        boolean merged() {
            return source == null;
        }
    }

    /**
     * One source of a query level.
     *
     * @param name        the exposed name as a diagnostic writes it, and
     *                    {@code null} where a qualifier cannot name the source
     * @param stored      the exposed name as PostgreSQL stores it
     * @param schema      the schema that may qualify the name, {@code ""} for one
     *                    that is not known, and {@code null} for a source no
     *                    schema qualifies
     * @param table       the name a diagnostic of a qualified column writes
     * @param columns     the known columns
     * @param complete    whether those are all the columns
     * @param system      whether it has PostgreSQL's system columns
     * @param unqualified whether an unqualified name reads its columns
     * @param scalar      whether its row is the one value of a function call
     * @param members     the exposed names a join joins, and none for any other
     *                    source
     */
    record Relation(
        String name,
        String stored,
        String schema,
        String table,
        List<NamedColumn> columns,
        boolean complete,
        boolean system,
        boolean unqualified,
        boolean scalar,
        List<String> members
    ) {

        /** A source that is no relation of the schema. */
        static Relation derived(String name, List<NamedColumn> columns, boolean complete) {
            return new Relation(
                name, name, null, name, columns, complete, false, true, false, List.of()
            );
        }

        /** The same source with its columns readable through its name alone. */
        Relation hidden() {
            return new Relation(
                name, stored, schema, table, columns, complete, system, false, scalar, members
            );
        }

        boolean answers(String qualifyingSchema) {
            return qualifyingSchema == null
                || (schema != null
                    && (schema.isEmpty() || schema.equalsIgnoreCase(qualifyingSchema)));
        }

        /**
         * The columns of one stored name: the exact ones, and otherwise those
         * that differ in letter case.
         */
        List<NamedColumn> matching(String column) {
            List<NamedColumn> exact = columns.stream()
                .filter(known -> known.stored().equals(column))
                .toList();

            return exact.isEmpty()
                ? columns.stream().filter(known -> known.stored().equalsIgnoreCase(column)).toList()
                : exact;
        }

        List<String> columnNames() {
            return columns.stream().map(NamedColumn::name).toList();
        }

        /** The source a diagnostic names for one of the columns. */
        String sourceOf(NamedColumn column) {
            return column.merged() && !members.isEmpty()
                ? String.join(" JOIN ", members)
                : column.source();
        }
    }

    /**
     * One {@code WITH} item. Its columns are not known until its body is
     * checked, so an item read before that is incomplete.
     */
    static final class WithItem {

        private final String name;

        private List<NamedColumn> columns;

        private boolean complete;

        WithItem(String name, List<NamedColumn> listedColumns) {
            this.name = name;
            this.columns = listedColumns;
        }

        void define(List<NamedColumn> definedColumns, boolean allKnown) {
            columns = definedColumns;
            complete = allKnown;
        }

        String name() {
            return name;
        }

        List<NamedColumn> columns() {
            return columns;
        }

        boolean complete() {
            return complete;
        }
    }
}
