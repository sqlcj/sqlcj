package org.sqlcj.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionSettingsTest {

    private static final Map<String, String> ENVIRONMENT = Map.of(
        "SQLCJ_DATABASE_URL",
        "jdbc:postgresql://variable/app",
        "SQLCJ_DATABASE_USER",
        "variable_user",
        "SQLCJ_DATABASE_PASSWORD",
        "secret"
    );

    @Test
    void shouldReadTheEnvironment() {
        assertEquals(
            new ConnectionSettings("jdbc:postgresql://variable/app", "variable_user", "secret"),
            ConnectionSettings.resolve(null, " ", ENVIRONMENT)
        );
    }

    @Test
    void shouldPreferAnExplicitValueToItsVariable() {
        assertEquals(
            new ConnectionSettings("jdbc:postgresql://option/app", "option_user", "secret"),
            ConnectionSettings.resolve("jdbc:postgresql://option/app", "option_user", ENVIRONMENT)
        );
    }

    @Test
    void shouldLeaveAnUnsetUserAndPasswordOpen() {
        assertEquals(
            new ConnectionSettings("jdbc:postgresql:app", null, null),
            ConnectionSettings.resolve("jdbc:postgresql:app", null, Map.of("SQLCJ_DATABASE_PASSWORD", ""))
        );
    }

    @Test
    void shouldNameTheVariableOfAMissingUrl() {
        assertTrue(rejection(null).contains("SQLCJ_DATABASE_URL"));
        assertTrue(rejection("").contains("SQLCJ_DATABASE_URL"));
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "jdbc:postgresql://localhost/app?password=hunter2",
            "jdbc:postgresql://localhost/app?user=me&PASSWORD=hunter2",
            "jdbc:postgresql://localhost/app&password=hunter2",
            "jdbc:postgresql://me:hunter2@localhost/app",
            "jdbc:postgresql://me:hun/ter2@localhost/app",
            "postgresql://me:hunter2@localhost/app"
        }
    )
    void shouldRefuseAPasswordInTheUrl(String url) {
        String message = rejection(url);

        assertTrue(message.contains("SQLCJ_DATABASE_PASSWORD"), message);
        assertFalse(message.contains("ter2"), message);
        assertFalse(message.contains("localhost"), message);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "jdbc:mysql://secret-host/app",
            "jdbc:postgresql://secret-host",
            "jdbc:postgresql://secret-host:port/app"
        }
    )
    void shouldRefuseAUrlTheDriverCannotReadWithoutShowingIt(String url) {
        String message = rejection(url);

        assertTrue(message.contains("not a PostgreSQL JDBC URL"), message);
        assertFalse(message.contains("secret-host"), message);
    }

    /** An option wins over the URL's own user, and the only password is the variable's. */
    @Test
    void shouldGiveTheDriverTheResolvedUserAndPassword() {
        var properties = DatabaseConnection.properties(
            new ConnectionSettings(
                "jdbc:postgresql://host:5433/app?user=url_user&preferQueryMode=simple",
                "option_user",
                null
            )
        );

        assertEquals("host", properties.getProperty("PGHOST"));
        assertEquals("5433", properties.getProperty("PGPORT"));
        assertEquals("app", properties.getProperty("PGDBNAME"));
        assertEquals("option_user", properties.getProperty("user"));
        assertEquals("", properties.getProperty("password"));
        assertEquals("extended", properties.getProperty("preferQueryMode"));
    }

    @Test
    void shouldShowNeitherTheUrlNorThePassword() {
        String text = ConnectionSettings.resolve(null, null, ENVIRONMENT).toString();

        assertFalse(text.contains("variable/app"), text);
        assertFalse(text.contains("secret"), text);
    }

    private static String rejection(String url) {
        return assertThrows(
            IllegalArgumentException.class,
            () -> ConnectionSettings.resolve(url, null, Map.of())
        ).getMessage();
    }
}
