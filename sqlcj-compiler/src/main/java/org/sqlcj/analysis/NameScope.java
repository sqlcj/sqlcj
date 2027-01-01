package org.sqlcj.analysis;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * One query level of the names check.
 *
 * @param sources    the sources a name resolves against there
 * @param unreadable the sources a {@code LATERAL} item sees and may not read:
 *                   the target of a write, and the left side of a {@code RIGHT}
 *                   or {@code FULL} join. A name one of them has goes to no
 *                   level further out
 * @param outer      the level around it, and {@code null} for the outermost
 * @param withItems  the {@code WITH} items in scope
 */
record NameScope(
    List<Relation> sources,
    List<Relation> unreadable,
    NameScope outer,
    List<WithItem> withItems
) {

    /** A level without a source out of its reach. */
    NameScope(List<Relation> sources, NameScope outer, List<WithItem> withItems) {
        this(sources, List.of(), outer, withItems);
    }

    /** The same level with other sources. */
    NameScope of(List<Relation> visible) {
        return of(visible, List.of());
    }

    /** The same level with other sources, some of them out of its reach. */
    NameScope of(List<Relation> visible, List<Relation> outOfReach) {
        return new NameScope(visible, outOfReach, outer, withItems);
    }

    /** The exposed names of every level that a diagnostic lists, from the innermost outward. */
    List<Name> sourceNames() {
        List<Name> names = new ArrayList<>();
        Set<String> hidden = new HashSet<>();

        for (NameScope level = this; level != null; level = level.outer) {
            level.unreadable.forEach(source -> hidden.add(source.stored()));
            level.sources.stream()
                .filter(source -> source.name() != null && source.name().written() != null)
                .filter(source -> !hidden.contains(source.stored()))
                .forEach(source -> names.add(source.name()));
        }

        return names;
    }

    /** The column names of every level, from the innermost outward. */
    List<Name> columnNames() {
        List<Name> names = new ArrayList<>();
        Set<String> hidden = new HashSet<>();

        for (NameScope level = this; level != null; level = level.outer) {
            level.unreadable.forEach(
                source -> source.columnNames().forEach(name -> hidden.add(name.stored()))
            );
            level.sources.stream()
                .flatMap(source -> source.columnNames().stream())
                .filter(name -> !hidden.contains(name.stored()))
                .forEach(names::add);
        }

        return names;
    }

    /**
     * The sources the innermost level with a match holds for one qualifier, and
     * none where that level may not read one of them.
     */
    List<Relation> named(String schema, String name) {
        for (NameScope level = this; level != null; level = level.outer) {
            if (
                level.unreadable.stream()
                    .anyMatch(source -> source.answers(schema) && name.equals(source.stored()))
            ) {
                return List.of();
            }

            List<Relation> matches = level.sources.stream()
                .filter(source -> source.answers(schema) && name.equals(source.stored()))
                .toList();

            if (!matches.isEmpty()) {
                return matches;
            }
        }

        return List.of();
    }

    /**
     * One name of a table, a source, or a column.
     *
     * @param written the name as its declaration writes it, without its SQL
     *                identifier delimiters, and {@code null} for a name no
     *                diagnostic lists
     * @param stored  the name PostgreSQL stores, which alone decides a match
     */
    record Name(String written, String stored) {

        /** A name known only as PostgreSQL stores it, or none. */
        static Name of(String stored) {
            return stored == null
                ? null
                : new Name(stored, stored);
        }
    }

    /**
     * One column of a source. The same instance stands for the same column
     * wherever a join passes it on, so two references read one column exactly
     * where they reach one instance.
     *
     * @param name   its name
     * @param source the exposed name of the source it belongs to, and
     *               {@code null} for a column a join merged from both its sides
     * @param mapped whether sqlcj maps its type, so that it is no array of rows
     */
    record NamedColumn(Name name, Name source, boolean mapped) {

        String stored() {
            return name.stored();
        }

        boolean merged() {
            return source == null;
        }
    }

    /**
     * One source of a query level.
     *
     * @param name        the exposed name, and {@code null} where a qualifier
     *                    cannot name the source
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
        Name name,
        String schema,
        Name table,
        List<NamedColumn> columns,
        boolean complete,
        boolean system,
        boolean unqualified,
        boolean scalar,
        List<Name> members
    ) {

        /** A source that is no relation of the schema. */
        static Relation derived(Name name, List<NamedColumn> columns, boolean complete) {
            return new Relation(
                name, null, name, columns, complete, false, true, false, List.of()
            );
        }

        /** The same source with its columns readable through its name alone. */
        Relation hidden() {
            return new Relation(
                name, schema, table, columns, complete, system, false, scalar, members
            );
        }

        /** The exposed name as PostgreSQL stores it, or {@code null}. */
        String stored() {
            return name == null
                ? null
                : name.stored();
        }

        boolean answers(String qualifyingSchema) {
            return qualifyingSchema == null
                || (schema != null
                    && (schema.isEmpty() || schema.equalsIgnoreCase(qualifyingSchema)));
        }

        /** The columns of one stored name. */
        List<NamedColumn> matching(String column) {
            return columns.stream().filter(known -> known.stored().equals(column)).toList();
        }

        List<Name> columnNames() {
            return columns.stream().map(NamedColumn::name).toList();
        }

        /** The sources one of the columns belongs to, which are several for a merged one. */
        List<Name> sourcesOf(NamedColumn column) {
            return column.merged()
                ? members
                : List.of(column.source());
        }
    }

    /**
     * One {@code WITH} item. Its columns are not known until its body is
     * checked, so an item read before that is incomplete. An item no source may
     * read carries the rejection that states why.
     */
    static final class WithItem {

        private final String name;

        private final String unreadable;

        private List<NamedColumn> columns;

        private boolean complete;

        WithItem(String name, List<NamedColumn> listedColumns, String unreadable) {
            this.name = name;
            this.unreadable = unreadable;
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

        /** The rejection of a read of this item, or {@code null}. */
        String unreadable() {
            return unreadable;
        }

        boolean complete() {
            return complete;
        }
    }
}
