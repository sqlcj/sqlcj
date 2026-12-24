package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.AlterEnumStmt;
import org.sqlcj.pgparser.nodes.AlterObjectSchemaStmt;
import org.sqlcj.pgparser.nodes.CreateDomainStmt;
import org.sqlcj.pgparser.nodes.CreateEnumStmt;
import org.sqlcj.pgparser.nodes.DropStmt;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.RenameStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies the enum type and domain statements of a schema source: the labels
 * one {@code CREATE TYPE ... AS ENUM} declares, every {@code ALTER TYPE}
 * action sqlcj models, and the base type one {@code CREATE DOMAIN} is declared
 * over, with the renames and the removals the schema's domains follow. It reads
 * the parser it belongs to for the lookups, the diagnostics, and the column
 * type mapping.
 */
final class EnumAndDomainParser {

    /** The token the name of a {@code CREATE} or {@code ALTER} stands at. */
    private static final int NAME_TOKEN = 2;

    /** The parser these types are applied for. */
    private final DdlSchemaParser parser;

    EnumAndDomainParser(DdlSchemaParser parser) {
        this.parser = parser;
    }

    /**
     * Appends one enum type with its declared labels, and replaces a modeled
     * enum of the same name in its position, because the {@code DROP TYPE} that
     * freed the name is never seen. A repeated label fails, as PostgreSQL
     * rejects it. An enum is the only kind of {@code CREATE TYPE} sqlcj
     * models; one of any other kind is ignored, and a column of such a type is
     * recorded with its declared type. A type of a schema sqlcj does not model
     * is ignored as well.
     *
     * <p>A modeled domain of the name is removed, because PostgreSQL holds one
     * type of a name at a time, so the declared enum takes the name over.
     *
     * <p>The declared name is read from the statement's own tokens, because the
     * tree reports only the name PostgreSQL would store for it.
     */
    void applyCreateEnumType(
        CreateEnumStmt createEnum,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        SchemaNamespace namespace
    ) {
        String typeName = declaredTypeName(written, namespace);

        if (typeName == null) {
            return;
        }

        removeDomain(domains, typeName);

        int index = parser.support.indexOfEnum(enums, typeName);

        List<String> labels = new ArrayList<>();

        for (Node declaredLabel : createEnum.vals()) {
            if (!(declaredLabel instanceof StringValue value)) {
                continue;
            }

            if (labels.contains(value.sval())) {
                throw parser.support.labelAlreadyExists(typeName, value.sval());
            }

            labels.add(value.sval());
        }

        EnumType enumType = new EnumType(
            typeName,
            labels,
            parser.support.modeledName(createEnum.typeName(), namespace)
        );

        if (index < 0) {
            enums.add(enumType);

            return;
        }

        enums.set(index, enumType);
    }

    /**
     * The written spelling of one modeled type name, read from the token after
     * the statement's opening words, or the name PostgreSQL stores where the
     * tokens state none. A type sqlcj does not model stays {@code null}.
     */
    private String writtenTypeName(
        String modeledName,
        WrittenText written,
        SchemaNamespace namespace
    ) {
        if (modeledName == null) {
            return null;
        }

        String declaredName = declaredTypeName(written, namespace);

        return declaredName == null
            ? modeledName
            : declaredName;
    }

    /**
     * The modeled name the statement declares its type or domain under, read
     * from the token after its opening words, or {@code null} when the type
     * stands in a schema sqlcj does not model.
     */
    private String declaredTypeName(WrittenText written, SchemaNamespace namespace) {
        String declaredName = written.name(NAME_TOKEN);

        return declaredName == null
            ? null
            : namespace.modeledTypeName(declaredName);
    }

    /**
     * Applies one {@code ALTER TYPE} action on an enum type's labels: an added
     * label, in its stated position, and a renamed label, in its position, so
     * the modeled labels stay in PostgreSQL's sort order. A type of a schema
     * sqlcj does not model is ignored.
     *
     * <p>The type is named as the statement writes it, so a diagnostic quotes
     * the written spelling, while it is matched case-insensitively as every
     * other name is.
     */
    void applyAlterEnum(
        AlterEnumStmt alterEnum,
        WrittenText written,
        List<EnumType> enums,
        SchemaNamespace namespace
    ) {
        String typeName = writtenTypeName(
            parser.support.modeledName(alterEnum.typeName(), namespace),
            written,
            namespace
        );

        if (typeName == null) {
            return;
        }

        if (alterEnum.oldVal().isEmpty()) {
            applyAddEnumValue(alterEnum, typeName, enums);

            return;
        }

        renameEnumLabel(alterEnum, typeName, parser.support.indexOfEnum(enums, typeName), enums);
    }

    /**
     * Renames one label of an enum type in its position, so the modeled labels
     * keep PostgreSQL's sort order. A missing old label and a new label the
     * type already has both fail, as PostgreSQL rejects them.
     */
    private void renameEnumLabel(
        AlterEnumStmt alterEnum,
        String typeName,
        int index,
        List<EnumType> enums
    ) {
        if (index < 0) {
            throw parser.support.typeNotFound(typeName);
        }

        EnumType enumType = enums.get(index);
        String label = alterEnum.oldVal();
        String newLabel = alterEnum.newVal();

        int position = enumType.labels().indexOf(label);

        if (position < 0) {
            throw parser.support.labelNotFound(typeName, label);
        }

        if (enumType.labels().contains(newLabel)) {
            throw parser.support.labelAlreadyExists(typeName, newLabel);
        }

        List<String> labels = new ArrayList<>(enumType.labels());

        labels.set(position, newLabel);

        enums.set(index, new EnumType(enumType.name(), labels, enumType.sqlName()));
    }

    /**
     * Renames the one modeled type one {@code RENAME TO} names: a modeled
     * domain, which {@code ALTER TYPE} and {@code ALTER DOMAIN} rename alike,
     * and otherwise the modeled enum type of that name. A type sqlcj does not
     * model is ignored. Every column of a renamed type names it by its new name.
     */
    void renameType(
        RenameStmt rename,
        String newName,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        List<View> views,
        SchemaNamespace namespace
    ) {
        String typeName = parser.support.modeledName(rename.object(), namespace);

        if (typeName == null) {
            return;
        }

        int domain = indexOfDomain(domains, typeName);

        if (domain >= 0) {
            renameDomain(newName, domain, domains);
            tables.replaceAll(table -> renameColumnDomain(table, typeName, newName));

            return;
        }

        renameEnumType(
            newName,
            rename.newname(),
            typeName,
            parser.support.indexOfEnum(enums, typeName),
            enums,
            domains,
            tables,
            views
        );
    }

    /**
     * Renames one enum type in its position, keeping its labels, and renames
     * the type of every column of it, scalar and array alike, because a column
     * names its enum type by that name, and of every domain over it. A modeled
     * enum or domain of the new name is removed, because the
     * {@code DROP TYPE} that freed the name is never seen; a column still
     * naming the renamed enum keeps that name, so it is modeled as a column of
     * the renamed enum with its labels, the column PostgreSQL would have
     * removed.
     *
     * <p>The rename is recorded with every view recorded before it as well,
     * because PostgreSQL renames the type of a view's columns with it.
     */
    private void renameEnumType(
        String newName,
        String storedName,
        String typeName,
        int index,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        List<View> views
    ) {
        if (index < 0) {
            return;
        }

        parser.viewParser.recordViewEnumRename(views, typeName, newName);

        int replaced = parser.support.indexOfEnum(enums, newName);
        int renamed = index;

        if (replaced >= 0 && replaced != index) {
            enums.remove(replaced);

            if (replaced < index) {
                renamed--;
            }
        }

        enums.set(renamed, new EnumType(newName, enums.get(renamed).labels(), storedName));

        tables.replaceAll(table -> renameColumnEnumType(table, typeName, newName));

        removeDomain(domains, newName);

        domains.replaceAll(domain -> renameDomainEnumType(domain, typeName, newName));
    }

    /**
     * Rejects {@code SET SCHEMA} of a modeled enum type, because its columns
     * would keep the type in a namespace sqlcj does not model. A move into the
     * one namespace it models leaves the type where it already is, and a type
     * sqlcj does not model is ignored.
     */
    void moveTypeToSchema(
        AlterObjectSchemaStmt move,
        SourceStatement statement,
        WrittenText written,
        List<EnumType> enums,
        SchemaNamespace namespace
    ) {
        String typeName = writtenTypeName(
            parser.support.modeledName(move.object(), namespace),
            written,
            namespace
        );

        if (typeName == null || namespace.isModeled(move.newschema())) {
            return;
        }

        if (parser.support.indexOfEnum(enums, typeName) < 0) {
            return;
        }

        throw parser.support.unsupportedAlterTypeAction(
            "SET SCHEMA " + move.newschema(),
            statement.line()
        );
    }

    /** Renames the enum type of every column of {@code oldName}. */
    private Table renameColumnEnumType(Table table, String oldName, String newName) {
        List<Column> columns = new ArrayList<>(table.columns());

        for (int i = 0; i < columns.size(); i++) {
            Column column = columns.get(i);

            if (column.enumType() == null || !column.enumType().equalsIgnoreCase(oldName)) {
                continue;
            }

            columns.set(
                i,
                new Column(
                    column.name(),
                    column.type(),
                    column.nullable(),
                    column.unsupportedType(),
                    newName,
                    column.array(),
                    column.blankPadded(),
                    column.sqlName(),
                    column.domain(),
                    column.override()
                )
            );
        }

        return new Table(
            table.name(),
            columns,
            table.constraints(),
            table.partitionOf(),
            table.sqlName()
        );
    }

    /** Renames the domain of every column of {@code oldName}. */
    private Table renameColumnDomain(Table table, String oldName, String newName) {
        List<Column> columns = new ArrayList<>(table.columns());

        for (int i = 0; i < columns.size(); i++) {
            Column column = columns.get(i);

            if (column.domain() == null || !column.domain().equalsIgnoreCase(oldName)) {
                continue;
            }

            columns.set(
                i,
                new Column(
                    column.name(),
                    column.type(),
                    column.nullable(),
                    column.unsupportedType(),
                    column.enumType(),
                    column.array(),
                    column.blankPadded(),
                    column.sqlName(),
                    newName,
                    column.override()
                )
            );
        }

        return new Table(
            table.name(),
            columns,
            table.constraints(),
            table.partitionOf(),
            table.sqlName()
        );
    }

    /**
     * Inserts one label into an enum type: after the last label by default, and
     * otherwise directly before or after the stated neighbor, so the modeled
     * labels stay in PostgreSQL's sort order.
     *
     * <p>As PostgreSQL does, {@code IF NOT EXISTS} is decided by the label
     * alone: a label the type already has is a no-op even when the stated
     * neighbor is not one of its labels.
     */
    private void applyAddEnumValue(
        AlterEnumStmt alterEnum,
        String typeName,
        List<EnumType> enums
    ) {
        int index = parser.support.indexOfEnum(enums, typeName);

        if (index < 0) {
            throw parser.support.typeNotFound(typeName);
        }

        EnumType enumType = enums.get(index);
        String label = alterEnum.newVal();

        if (enumType.labels().contains(label)) {
            if (alterEnum.skipIfNewValExists()) {
                return;
            }

            throw parser.support.labelAlreadyExists(typeName, label);
        }

        List<String> labels = new ArrayList<>(enumType.labels());

        labels.add(labelPosition(alterEnum, enumType), label);

        enums.set(index, new EnumType(enumType.name(), labels, enumType.sqlName()));
    }

    /** The position an added label takes among the type's existing labels. */
    private int labelPosition(AlterEnumStmt alterEnum, EnumType enumType) {
        String neighbor = alterEnum.newValNeighbor();

        if (neighbor.isEmpty()) {
            return enumType.labels().size();
        }

        int index = enumType.labels().indexOf(neighbor);

        if (index < 0) {
            throw parser.support.labelNotFound(enumType.name(), neighbor);
        }

        return alterEnum.newValIsAfter()
            ? index + 1
            : index;
    }

    /**
     * Appends one domain over the type it is declared over, resolved against
     * the enum types and the domains the statements before it left, so a
     * domain over a domain carries the same type its base does. A domain over
     * a type sqlcj does not map is modeled with no type, so a column of it is
     * recorded with its declared type.
     *
     * <p>A modeled domain of the same name is replaced in its position,
     * because the {@code DROP DOMAIN} that freed the name may be one sqlcj
     * never sees. A domain of a schema sqlcj does not model is ignored.
     */
    void applyCreateDomain(
        CreateDomainStmt createDomain,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        SchemaNamespace namespace
    ) {
        String typeName = declaredTypeName(written, namespace);
        TypeName declaredType = createDomain.typeName();

        if (typeName == null || declaredType == null) {
            return;
        }

        ColumnTypeMapping.MappedType base = parser.columnTypeMapping.map(
            written.typeSpelling(declaredType),
            declaredType.arrayBounds().size(),
            enums,
            domains,
            namespace
        );

        addDomain(
            base.mapped()
                ? new DomainType(
                    typeName,
                    base.type(),
                    base.enumType(),
                    base.array(),
                    base.blankPadded()
                )
                : new DomainType(typeName, null, null, false, false),
            domains
        );
    }

    /**
     * Removes every modeled domain one {@code DROP DOMAIN} names. A name sqlcj
     * does not model, one of another schema included, is skipped, as a
     * {@code DROP TABLE} skips one.
     *
     * <p>The columns of a dropped domain are not changed: PostgreSQL removes
     * them only with {@code CASCADE}, and a column already resolved keeps the
     * type its own statement gave it in any case.
     */
    void applyDropDomain(
        DropStmt drop,
        List<DomainType> domains,
        SchemaNamespace namespace
    ) {
        for (Node dropped : drop.objects()) {
            String typeName = parser.support.modeledName(dropped, namespace);

            if (typeName != null) {
                removeDomain(domains, typeName);
            }
        }
    }

    /**
     * Appends one domain, and replaces a modeled domain of the same name in
     * its position.
     */
    private void addDomain(DomainType domain, List<DomainType> domains) {
        int index = indexOfDomain(domains, domain.name());

        if (index < 0) {
            domains.add(domain);

            return;
        }

        domains.set(index, domain);
    }

    /**
     * Renames one domain in its position, keeping the type it is declared
     * over. A modeled domain of the new name is removed, because PostgreSQL
     * holds one type of a name at a time.
     */
    private void renameDomain(String newName, int index, List<DomainType> domains) {
        int replaced = indexOfDomain(domains, newName);
        int renamed = index;

        if (replaced >= 0 && replaced != index) {
            domains.remove(replaced);

            if (replaced < index) {
                renamed--;
            }
        }

        DomainType domain = domains.get(renamed);

        domains.set(
            renamed,
            new DomainType(
                newName,
                domain.type(),
                domain.enumType(),
                domain.array(),
                domain.blankPadded()
            )
        );
    }

    /** Removes the modeled domain of {@code typeName}, if the schema has one. */
    private void removeDomain(List<DomainType> domains, String typeName) {
        int index = indexOfDomain(domains, typeName);

        if (index >= 0) {
            domains.remove(index);
        }
    }

    /** Names {@code newName} as the enum type of a domain over {@code oldName}. */
    private DomainType renameDomainEnumType(DomainType domain, String oldName, String newName) {
        if (domain.enumType() == null || !domain.enumType().equalsIgnoreCase(oldName)) {
            return domain;
        }

        return new DomainType(
            domain.name(),
            domain.type(),
            newName,
            domain.array(),
            domain.blankPadded()
        );
    }

    /** Domain names are matched case-insensitively, as a column names them. */
    private int indexOfDomain(List<DomainType> domains, String typeName) {
        for (int i = 0; i < domains.size(); i++) {
            if (domains.get(i).name().equalsIgnoreCase(typeName)) {
                return i;
            }
        }

        return -1;
    }
}
