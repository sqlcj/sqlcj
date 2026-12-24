package org.sqlcj.verify;

import org.postgresql.Driver;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.Field;
import org.postgresql.core.ParameterList;
import org.postgresql.core.Query;
import org.postgresql.core.QueryExecutor;
import org.postgresql.core.ResultCursor;
import org.postgresql.core.ResultHandlerBase;
import org.postgresql.core.Tuple;
import org.postgresql.util.PSQLException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The connection one verification describes its statements on.
 *
 * <p>The driver is opened directly rather than through {@code DriverManager},
 * which finds no driver of a build tool's plugin class loader.
 *
 * <p>A statement is described through the driver's own query executor, the one
 * its {@code PreparedStatement} uses, because the JDBC metadata names a type
 * instead of identifying it: it answers {@code serial} for an {@code int4}
 * column with a sequence default, and an unqualified name depends on the
 * {@code search_path}.
 */
final class DatabaseConnection implements AutoCloseable {

    /** The URL that takes every part of the address from the properties. */
    private static final String URL_OF_PROPERTIES = "jdbc:postgresql://";

    /** Only parse and describe the statement, under no name, and execute nothing. */
    private static final int DESCRIBE = QueryExecutor.QUERY_ONESHOT
        | QueryExecutor.QUERY_DESCRIBE_ONLY
        | QueryExecutor.QUERY_SUPPRESS_BEGIN;

    private static final String SET_SEARCH_PATH = """
        SELECT pg_catalog.set_config(
            'search_path',
            pg_catalog.concat_ws(
                ', ',
                pg_catalog.quote_ident(?),
                NULLIF(pg_catalog.current_setting('search_path'), '')
            ),
            true
        )
        """;

    private static final String SELECT_TYPE = """
        SELECT type.typname, type.typtype, type.typbasetype, element.oid
        FROM pg_catalog.pg_type AS type
        LEFT JOIN pg_catalog.pg_type AS element
            ON element.oid = type.typelem AND element.typarray = type.oid
        WHERE type.oid = ?
        """;

    /**
     * The logger above every logger of the driver. The driver logs a URL it
     * cannot parse as a warning, which the JVM prints on standard error.
     */
    private static final Logger DRIVER_LOGGER = Logger.getLogger("org.postgresql");

    private final Connection connection;

    /** The types read so far, by their object identifier. */
    private final Map<Integer, PostgresType> types = new HashMap<>();

    private DatabaseConnection(Connection connection) {
        this.connection = connection;
    }

    static DatabaseConnection open(ConnectionSettings settings) throws SQLException {
        Properties properties = properties(settings);
        Connection connection = withoutLogging(() -> new Driver().connect(URL_OF_PROPERTIES, properties));

        try {
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            connection.close();

            throw e;
        }

        return new DatabaseConnection(connection);
    }

    /**
     * The driver's properties for the settings, whose user wins over a user of
     * the URL, or {@code null} when the driver cannot read the URL. The
     * password is always stated, so that the driver looks for no other one.
     */
    static Properties properties(ConnectionSettings settings) {
        Properties stated = new Properties();

        stated.setProperty("password", settings.password() == null ? "" : settings.password());

        Properties properties = withoutLogging(() -> Driver.parseURL(settings.url(), stated));

        if (properties == null) {
            return null;
        }

        if (settings.user() != null) {
            properties.setProperty("user", settings.user());
        }

        // The simple protocol cannot describe a statement; the driver would execute it.
        properties.setProperty("preferQueryMode", "extended");

        return properties;
    }

    /**
     * Runs one call with the driver's log off. Overlapping calls would restore
     * each other's level, so the logger is also the lock: it is one object for
     * the whole JVM, while a parallel build may load this class several times.
     */
    private static <T, E extends Exception> T withoutLogging(DriverCall<T, E> call) throws E {
        synchronized (DRIVER_LOGGER) {
            Level level = DRIVER_LOGGER.getLevel();

            DRIVER_LOGGER.setLevel(Level.OFF);

            try {
                return call.run();
            } finally {
                DRIVER_LOGGER.setLevel(level);
            }
        }
    }

    /**
     * PostgreSQL's description of one statement, or its rejection, read in a
     * read-only transaction of its own that is rolled back.
     *
     * @param namespace the schema unqualified names are looked up in first, and
     *                  {@code null} to leave that to the connection
     * @throws SQLException when the connection fails, rather than the statement
     */
    StatementDescription describe(String sql, String namespace) throws SQLException {
        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET TRANSACTION READ ONLY");
            }

            if (namespace != null) {
                try (PreparedStatement statement = connection.prepareStatement(SET_SEARCH_PATH)) {
                    statement.setString(1, namespace);
                    statement.execute();
                }
            }

            return describe(sql);
        } finally {
            if (!connection.isClosed()) {
                connection.rollback();
            }
        }
    }

    private StatementDescription describe(String sql) throws SQLException {
        QueryExecutor executor = connection.unwrap(BaseConnection.class).getQueryExecutor();
        ResultFields result = new ResultFields();
        ParameterList parameters;

        try {
            Query query = executor.createQuery(sql, true, true).query;

            parameters = query.createParameterList();
            executor.execute(query, parameters, result, 0, 0, DESCRIBE);
        } catch (SQLException e) {
            if (connection.isClosed()) {
                throw e;
            }

            return StatementDescription.rejected(reason(e));
        }

        List<PostgresType> columnTypes = new ArrayList<>();
        List<PostgresType> parameterTypes = new ArrayList<>();

        for (Field field : result.fields) {
            columnTypes.add(type(field.getOID()));
        }

        for (int oid : parameters.getTypeOIDs()) {
            parameterTypes.add(type(oid));
        }

        return new StatementDescription(columnTypes, parameterTypes, null);
    }

    /**
     * One type by its object identifier, where a domain is the type it is
     * declared over, through every domain between them, and an array of a
     * domain is an array of that type.
     */
    private PostgresType type(int oid) throws SQLException {
        PostgresType known = types.get(oid);

        if (known != null) {
            return known;
        }

        PostgresType type;

        try (PreparedStatement statement = connection.prepareStatement(SELECT_TYPE)) {
            statement.setLong(1, Integer.toUnsignedLong(oid));

            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    throw new SQLException("PostgreSQL has no type of the identifier " + Integer.toUnsignedLong(oid));
                }

                String kind = row.getString(2);
                int base = (int) row.getLong(3);
                int element = (int) row.getLong(4);

                if (kind.equals("d")) {
                    type = type(base);
                } else if (element != 0) {
                    PostgresType elementType = type(element);

                    type = new PostgresType(elementType.toString(), true, elementType.enumeration());
                } else {
                    type = new PostgresType(row.getString(1), false, kind.equals("e"));
                }
            }
        }

        types.put(oid, type);

        return type;
    }

    /** PostgreSQL's own message, without the driver's severity and position. */
    static String reason(SQLException e) {
        String message = e instanceof PSQLException failure && failure.getServerErrorMessage() != null
            ? failure.getServerErrorMessage().getMessage()
            : e.getMessage();

        return message == null
            ? "SQLSTATE " + e.getSQLState()
            : message.replaceAll("\\R\\s*", " ");
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }

    /** The result columns a described statement reports, and none without a result. */
    private static final class ResultFields extends ResultHandlerBase {

        private Field[] fields = {};

        @Override
        public void handleResultRows(
            Query query,
            Field[] described,
            List<Tuple> tuples,
            ResultCursor cursor
        ) {
            fields = described;
        }

        /** A warning, such as a collation version notice, rejects nothing. */
        @Override
        public void handleWarning(SQLWarning warning) {
        }
    }

    @FunctionalInterface
    private interface DriverCall<T, E extends Exception> {

        T run() throws E;
    }
}
