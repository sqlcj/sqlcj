package org.sqlcj.config;

import org.sqlcj.generator.JavaCodeGenerator;

import javax.lang.model.SourceVersion;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Validates the structure and values of a loaded configuration against the
 * supported version {@code "1"} contract.
 */
final class ConfigValidator {

    private static final SourceVersion SOURCE_VERSION = SourceVersion.RELEASE_17;

    /**
     * Java 17 restricted identifiers. They are rejected as a group name so that
     * the configured value can be used unchanged as a generated type-name
     * prefix.
     */
    private static final Set<String> RESTRICTED_IDENTIFIERS = Set.of(
        "exports",
        "module",
        "open",
        "opens",
        "permits",
        "provides",
        "record",
        "requires",
        "sealed",
        "to",
        "transitive",
        "uses",
        "var",
        "with",
        "yield"
    );

    void validate(Config config, Path configFile) {
        validateVersion(config.version(), configFile);
        validateSql(config.sql(), configFile);
        validateJava(config.java(), configFile);
        validatePackages(config, configFile);
    }

    private void validateVersion(String version, Path configFile) {
        requireValue(version, "version", configFile);

        if (!Config.VERSION_1.equals(version)) {
            throw invalid(
                configFile,
                "unsupported 'version' value '%s', expected '%s'"
                    .formatted(version, Config.VERSION_1)
            );
        }
    }

    private void validateSql(List<SqlConfig> sql, Path configFile) {
        if (sql == null) {
            throw invalid(configFile, "'sql' is required");
        }

        if (sql.isEmpty()) {
            throw invalid(configFile, "'sql' must contain at least one entry");
        }

        for (int i = 0; i < sql.size(); i++) {
            SqlConfig entry = sql.get(i);

            if (entry == null) {
                throw invalid(configFile, "'sql[%d]' must not be null".formatted(i));
            }

            validateName(entry.name(), i, configFile);

            validateSchema(entry.schema(), i, configFile);
            requirePath(entry.queries(), "sql[%d].queries".formatted(i), configFile);
            validateNamespace(entry.namespace(), i, configFile);

            if (entry.java() != null) {
                validatePackage(
                    entry.java().packageName(),
                    "sql[%d].java.package".formatted(i),
                    configFile
                );
                validateOverrides(
                    entry.java().overrides(),
                    "sql[%d].java.overrides".formatted(i),
                    configFile
                );
            }
        }
    }

    private void validateSchema(List<String> schema, int index, Path configFile) {
        String field = "sql[%d].schema".formatted(index);

        if (schema == null) {
            throw invalid(configFile, "'%s' is required".formatted(field));
        }

        validateValues(schema, field, "path", configFile);

        for (String path : schema) {
            requirePath(path, field, configFile);
        }
    }

    /**
     * Requires at least one value of a field that takes one value or a list, and
     * no blank one. A single configured value is reported as the field itself,
     * so the single-value form keeps its diagnostics, while one value of a longer
     * list is reported with its index.
     */
    private void validateValues(List<String> values, String field, String kind, Path configFile) {
        if (values.isEmpty()) {
            throw invalid(
                configFile,
                "'%s' must contain at least one %s".formatted(field, kind)
            );
        }

        if (values.size() == 1) {
            requireValue(values.get(0), field, configFile);

            return;
        }

        for (int i = 0; i < values.size(); i++) {
            requireValue(values.get(i), "%s[%d]".formatted(field, i), configFile);
        }
    }

    /**
     * Accepts an entry that names no schema of its own, which models
     * {@code public}, and requires a stated one to name a schema.
     */
    private void validateNamespace(String namespace, int index, Path configFile) {
        if (namespace == null) {
            return;
        }

        requireValue(namespace, "sql[%d].namespace".formatted(index), configFile);
    }

    /**
     * Requires a group name that can be used unchanged as the prefix of the
     * generated repository type name.
     */
    private void validateName(String name, int index, Path configFile) {
        String field = "sql[%d].name".formatted(index);

        requireValue(name, field, configFile);

        if (!isGroupName(name)) {
            throw invalid(
                configFile,
                "'%s' value '%s' is not a valid Java identifier for a generated repository name"
                    .formatted(field, name)
            );
        }
    }

    private boolean isGroupName(String name) {
        return SourceVersion.isIdentifier(name)
            && !SourceVersion.isKeyword(name, SOURCE_VERSION)
            && !RESTRICTED_IDENTIFIERS.contains(name);
    }

    private void validateJava(JavaConfig java, Path configFile) {
        if (java == null) {
            throw invalid(configFile, "'java' is required");
        }

        requirePath(java.out(), "java.out", configFile);
        validatePackage(java.packageName(), "java.package", configFile);
        validateOverrides(java.overrides(), "java.overrides", configFile);
    }

    /**
     * Requires every field of every configured type override, which names either
     * a type or columns. The type and the columns themselves are read against the
     * schema they belong to, when the configuration is compiled.
     */
    private void validateOverrides(List<OverrideConfig> overrides, String field, Path configFile) {
        for (int i = 0; i < overrides.size(); i++) {
            OverrideConfig override = overrides.get(i);
            String item = "%s[%d]".formatted(field, i);

            if (override == null) {
                throw invalid(configFile, "'%s' must not be null".formatted(item));
            }

            if (override.type() != null && override.column() != null) {
                throw invalid(
                    configFile,
                    "'%s' must state either 'type' or 'column', not both".formatted(item)
                );
            }

            if (override.type() == null && override.column() == null) {
                throw invalid(
                    configFile,
                    "'%s' must state either 'type' or 'column'".formatted(item)
                );
            }

            if (override.column() == null) {
                requireValue(override.type(), item + ".type", configFile);
            } else {
                validateValues(override.column(), item + ".column", "column", configFile);
            }

            validateClassName(override.javaType(), item + ".javaType", configFile);
            validateClassName(override.converter(), item + ".converter", configFile);
        }
    }

    /**
     * Requires the qualified name of a class, whose nested classes are written
     * with {@code .}. A class of the unnamed package cannot be named by a
     * generated file, and type arguments and arrays are not supported.
     */
    private void validateClassName(String className, String field, Path configFile) {
        requireValue(className, field, configFile);

        if (!SourceVersion.isName(className, SOURCE_VERSION) || className.indexOf('.') < 0) {
            throw invalid(
                configFile,
                "'%s' value '%s' is not a qualified Java class name"
                    .formatted(field, className)
            );
        }
    }

    private void validatePackage(String packageName, String field, Path configFile) {
        requireValue(packageName, field, configFile);

        if (!SourceVersion.isName(packageName)) {
            throw invalid(
                configFile,
                "'%s' value '%s' is not a valid Java package name"
                    .formatted(field, packageName)
            );
        }
    }

    /**
     * Compares the packages the entries generate into with each other. Entries
     * of equal packages are one package's, so they are never in conflict, and a
     * {@code java.package} every entry replaces is no entry's package and is
     * not compared.
     */
    private void validatePackages(Config config, Path configFile) {
        List<SqlConfig> sql = config.sql();

        for (int i = 1; i < sql.size(); i++) {
            PackageField later = packageField(config, i);

            for (int j = 0; j < i; j++) {
                PackageField earlier = packageField(config, j);

                if (later.value().equals(earlier.value())) {
                    continue;
                }

                if (later.portabilityKey().equals(earlier.portabilityKey())) {
                    throw invalid(
                        configFile,
                        "%s and %s differ only by case".formatted(later, earlier)
                    );
                }

                requireOutside(later, earlier, configFile);
                requireOutside(earlier, later, configFile);
            }
        }
    }

    private PackageField packageField(Config config, int index) {
        SqlConfig entry = config.sql().get(index);

        return new PackageField(
            entry.java() == null ? "java.package" : "sql[%d].java.package".formatted(index),
            config.packageName(entry)
        );
    }

    /**
     * Rejects a package that is, or lies inside, a subpackage another package
     * generates its own files into. They are compared ignoring case, because
     * the two are one directory on a case-insensitive filesystem.
     */
    private void requireOutside(PackageField inner, PackageField outer, Path configFile) {
        for (String subpackage : JavaCodeGenerator.SUBPACKAGES) {
            String generated = outer.portabilityKey() + "." + subpackage;

            if ((inner.portabilityKey() + ".").startsWith(generated + ".")) {
                throw invalid(
                    configFile,
                    "%s must not equal or lie inside the generated subpackage '%s' of %s"
                        .formatted(inner, subpackage, outer)
                );
            }
        }
    }

    /** Requires a value that can name a file on this machine. */
    private void requirePath(String value, String field, Path configFile) {
        requireValue(value, field, configFile);

        try {
            Path.of(value);
        } catch (InvalidPathException e) {
            throw invalid(
                configFile,
                "'%s' value '%s' is not a valid path".formatted(field, value)
            );
        }
    }

    private void requireValue(String value, String field, Path configFile) {
        if (value == null) {
            throw invalid(configFile, "'%s' is required".formatted(field));
        }

        if (value.isBlank()) {
            throw invalid(configFile, "'%s' must not be blank".formatted(field));
        }
    }

    private ConfigurationException invalid(Path configFile, String detail) {
        return new ConfigurationException(
            "Invalid configuration in %s: %s".formatted(configFile, detail)
        );
    }

    /** The field one entry's package is stated by, and the package. */
    private record PackageField(String field, String value) {

        String portabilityKey() {
            return value.toLowerCase(Locale.ROOT);
        }

        @Override
        public String toString() {
            return "'%s' value '%s'".formatted(field, value);
        }
    }
}
