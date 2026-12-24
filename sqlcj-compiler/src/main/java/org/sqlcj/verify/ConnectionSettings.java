package org.sqlcj.verify;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * How a verification reaches the database, whichever tool runs it. No text of
 * these settings, and no failure to resolve them, states the URL or the
 * password.
 *
 * @param url      the JDBC URL of the migrated database
 * @param user     the user to connect as, and {@code null} for the user the URL
 *                 or the driver states
 * @param password the user's password, and {@code null} when none is set
 */
public record ConnectionSettings(String url, String user, String password) {

    static final String URL_VARIABLE = "SQLCJ_DATABASE_URL";

    static final String USER_VARIABLE = "SQLCJ_DATABASE_USER";

    static final String PASSWORD_VARIABLE = "SQLCJ_DATABASE_PASSWORD";

    /** The password argument of a URL; {@code sslpassword} opens a key file. */
    private static final Pattern PASSWORD_ARGUMENT = Pattern.compile("(?<!ssl)password=", Pattern.CASE_INSENSITIVE);

    /** The user information of a URL's authority, as in {@code //user:secret@host/}. */
    private static final Pattern USER_INFORMATION = Pattern.compile("^[^?]*@");

    /**
     * Resolves the settings from what the user passes explicitly, which wins,
     * and the environment. A blank value counts as none. The password is read
     * from the environment alone, so that no command line or build file holds
     * it.
     *
     * @throws IllegalArgumentException when no URL is given, when the URL
     *     carries a password, or when it is no PostgreSQL JDBC URL
     */
    public static ConnectionSettings resolve(String url, String user, Map<String, String> environment) {
        String resolvedUrl = given(url, environment.get(URL_VARIABLE));

        if (resolvedUrl == null) {
            throw new IllegalArgumentException(
                "No database URL is given; set " + URL_VARIABLE + " to a URL such as jdbc:postgresql://localhost/app"
            );
        }

        if (PASSWORD_ARGUMENT.matcher(resolvedUrl).find() || USER_INFORMATION.matcher(resolvedUrl).find()) {
            throw new IllegalArgumentException(
                "The database URL must not carry a password; set " + PASSWORD_VARIABLE + " instead"
            );
        }

        ConnectionSettings settings = new ConnectionSettings(
            resolvedUrl,
            given(user, environment.get(USER_VARIABLE)),
            given(environment.get(PASSWORD_VARIABLE), null)
        );

        if (DatabaseConnection.properties(settings) == null) {
            throw new IllegalArgumentException(
                "The database URL is not a PostgreSQL JDBC URL such as jdbc:postgresql://localhost/app"
            );
        }

        return settings;
    }

    private static String given(String explicit, String fallback) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }

        return fallback == null || fallback.isBlank()
            ? null
            : fallback;
    }

    @Override
    public String toString() {
        return "ConnectionSettings[user=" + user + "]";
    }
}
