package org.sqlcj.schema;

import java.util.List;

/**
 * One enum type declared by a schema source.
 *
 * @param name   the schema's declared name of the type
 * @param labels the labels of the type in PostgreSQL's sort order, which is the
 *               declared order with each added label in the position its
 *               {@code ALTER TYPE ... ADD VALUE} places it
 * @param sqlName the name PostgreSQL stores for the type, which differs from
 *                {@code name} only where the name is written undelimited with a
 *                letter PostgreSQL folds
 */
public record EnumType(
    String name,
    List<String> labels,
    String sqlName
) {

    public EnumType {
        labels = List.copyOf(labels);
    }

    /** An enum type PostgreSQL stores under the name it is known by. */
    public EnumType(String name, List<String> labels) {
        this(name, labels, name);
    }

    /** The enum type a schema declares under one name, whatever its case. */
    public static EnumType named(List<EnumType> enums, String name) {
        return enums.stream()
            .filter(candidate -> candidate.name().equalsIgnoreCase(name))
            .findFirst()
            .orElseThrow(
                () -> new IllegalStateException("Enum type not found in schema: " + name)
            );
    }
}
