package org.sqlcj.config;

import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.sqlcj.io.FileSystemReason;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonPointer;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.type.LogicalType;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.CharConversionException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class YamlConfigLoader implements ConfigLoader {

    private static final ObjectMapper OBJECT_MAPPER = YAMLMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .withCoercionConfig(
            LogicalType.Textual,
            coercion -> {
                coercion.setCoercion(
                    CoercionInputShape.Integer,
                    CoercionAction.Fail
                );
                coercion.setCoercion(
                    CoercionInputShape.Float,
                    CoercionAction.Fail
                );
                coercion.setCoercion(
                    CoercionInputShape.Boolean,
                    CoercionAction.Fail
                );
            }
        )
        .build();

    private final ConfigValidator validator = new ConfigValidator();

    @Override
    public Config load(Path path) {
        Path configFile = path.toAbsolutePath().normalize();

        Config config = read(configFile);

        validator.validate(config, configFile);

        return resolvePaths(config, configFile.getParent());
    }

    private Config read(Path configFile) {
        byte[] content = readBytes(configFile);

        Config config;

        try {
            config = OBJECT_MAPPER.readValue(content, Config.class);
        } catch (UnrecognizedPropertyException e) {
            int line = fieldLine(content, e.getPath());

            throw new ConfigurationException(
                "Invalid configuration in %s: unknown field '%s'%s"
                    .formatted(configFile, propertyPath(e), atLine(line)),
                line,
                e
            );
        } catch (MismatchedInputException e) {
            throw invalidValue(configFile, e);
        } catch (JacksonException e) {
            throw malformed(configFile, e);
        }

        if (config == null) {
            throw new ConfigurationException(
                "Configuration file is empty: " + configFile
            );
        }

        return config;
    }

    private byte[] readBytes(Path configFile) {
        try {
            return Files.readAllBytes(configFile);
        } catch (IOException e) {
            throw new ConfigurationException(
                "Cannot read configuration file: %s: %s"
                    .formatted(configFile, FileSystemReason.of(e)),
                e
            );
        }
    }

    /**
     * Translates a YAML syntax failure into a configuration diagnostic naming
     * the configuration file and the problem the YAML parser reports, with the
     * one-based line and column it reports the problem at.
     */
    private ConfigurationException malformed(Path configFile, JacksonException e) {
        if (cause(e, CharConversionException.class) != null) {
            return new ConfigurationException(
                "Malformed configuration file: %s: The file is not valid UTF-8".formatted(configFile),
                e
            );
        }

        MarkedYamlEngineException yamlFailure = cause(e, MarkedYamlEngineException.class);

        Optional<Mark> mark = yamlFailure == null
            ? Optional.empty()
            : yamlFailure.getProblemMark();

        // A YAML failure without a mark is located at the first line, wherever it is.
        int line = mark
            .map(problemMark -> problemMark.getLine() + 1)
            .orElseGet(() -> cause(e, YamlEngineException.class) == null ? line(e) : 0);

        String detail = mark
            .map(
                problemMark -> "%s at line %d, column %d".formatted(
                    yamlFailure.getProblem(),
                    problemMark.getLine() + 1,
                    problemMark.getColumn() + 1
                )
            )
            .orElseGet(() -> withoutToken(firstLine(e.getOriginalMessage(), e)) + atLine(line));

        return new ConfigurationException(
            "Malformed configuration file: %s: %s".formatted(configFile, detail),
            line,
            e
        );
    }

    /** The first failure of one type the exception chain carries, or {@code null}. */
    private <T extends Throwable> T cause(JacksonException e, Class<T> type) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return type.cast(cause);
            }
        }

        return null;
    }

    /** A message without the parser's own spelling of the token it read. */
    private String withoutToken(String message) {
        int token = message.indexOf(", got this instead:");

        return token < 0
            ? message
            : message.substring(0, token);
    }

    /** The one-based line a failure is located at, and {@code 0} for none. */
    private int line(JacksonException e) {
        TokenStreamLocation location = e.getLocation();

        return location == null
            ? 0
            : Math.max(location.getLineNr(), 0);
    }

    private String atLine(int line) {
        return line > 0
            ? " at line " + line
            : "";
    }

    /**
     * The one-based line of the field one path names, and {@code 0} when it is
     * not found. An unknown field is reported without a location, so the tokens
     * of the file are read again up to it.
     */
    private int fieldLine(byte[] content, List<JacksonException.Reference> path) {
        JsonPointer field = JsonPointer.empty();

        for (JacksonException.Reference reference : path) {
            field = reference.getPropertyName() == null
                ? field.appendIndex(reference.getIndex())
                : field.appendProperty(reference.getPropertyName());
        }

        try (JsonParser parser = OBJECT_MAPPER.createParser(content)) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token == JsonToken.PROPERTY_NAME && parser.streamReadContext().pathAsPointer().equals(field)) {
                    return parser.currentTokenLocation().getLineNr();
                }
            }
        } catch (JacksonException e) {
            // The mapping stopped at the field, so the rest of the file may be broken.
        }

        return 0;
    }

    private String firstLine(String message, JacksonException e) {
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }

        return message.lines()
            .findFirst()
            .orElse(message)
            .trim();
    }

    /**
     * Translates a Jackson mapping failure into a configuration diagnostic
     * naming the configuration file, the offending property path, and the
     * offending value or type as far as Jackson reports them.
     */
    private ConfigurationException invalidValue(Path configFile, MismatchedInputException e) {
        StringBuilder detail = new StringBuilder("invalid ");

        String property = propertyPath(e);

        if (property != null) {
            detail.append("'").append(property).append("' ");
        }

        detail.append("value");

        if (e instanceof InvalidFormatException format && format.getValue() != null) {
            detail.append(" '").append(format.getValue()).append("'");
        }

        String actualType = describeInputShape(e.getCurrentToken());

        if (actualType != null) {
            detail.append(" of type ").append(actualType);
        }

        String expectedType = describeExpectedType(e.getTargetType());

        if (expectedType != null) {
            detail.append(", expected ").append(expectedType);
        }

        int line = line(e);

        return new ConfigurationException(
            "Invalid configuration in %s: %s%s".formatted(configFile, detail, atLine(line)),
            line,
            e
        );
    }

    private String propertyPath(JacksonException e) {
        StringBuilder path = new StringBuilder();

        for (JacksonException.Reference reference : e.getPath()) {
            if (reference.getPropertyName() != null) {
                if (!path.isEmpty()) {
                    path.append(".");
                }

                path.append(reference.getPropertyName());
            } else if (reference.getIndex() >= 0) {
                path.append("[").append(reference.getIndex()).append("]");
            }
        }

        return path.isEmpty() ? null : path.toString();
    }

    private String describeInputShape(JsonToken token) {
        if (token == null) {
            return null;
        }

        return switch (token) {
            case VALUE_STRING -> "string";
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> "number";
            case VALUE_TRUE, VALUE_FALSE -> "boolean";
            case START_ARRAY -> "list";
            case START_OBJECT -> "mapping";
            case VALUE_NULL -> "null";
            default -> null;
        };
    }

    private String describeExpectedType(Class<?> targetType) {
        if (targetType == null) {
            return null;
        }

        if (targetType == String.class) {
            return "a string";
        }

        if (Collection.class.isAssignableFrom(targetType)) {
            return "a list";
        }

        if (targetType.isRecord() || Map.class.isAssignableFrom(targetType)) {
            return "a mapping";
        }

        return "a value of type " + targetType.getSimpleName();
    }

    private Config resolvePaths(Config config, Path baseDirectory) {
        List<SqlConfig> sql = config.sql().stream()
            .map(
                entry -> new SqlConfig(
                    entry.name(),
                    resolvePaths(entry.schema(), baseDirectory),
                    resolvePath(entry.queries(), baseDirectory),
                    entry.namespace(),
                    entry.java()
                )
            )
            .toList();

        JavaConfig java = new JavaConfig(
            resolvePath(config.java().out(), baseDirectory),
            config.java().packageName(),
            config.java().overrides()
        );

        return new Config(config.version(), sql, java);
    }

    private List<String> resolvePaths(List<String> values, Path baseDirectory) {
        return values.stream()
            .map(value -> resolvePath(value, baseDirectory))
            .toList();
    }

    private String resolvePath(String value, Path baseDirectory) {
        Path path = Path.of(value);

        if (path.isAbsolute()) {
            return path.normalize().toString();
        }

        return baseDirectory.resolve(path).normalize().toString();
    }
}
