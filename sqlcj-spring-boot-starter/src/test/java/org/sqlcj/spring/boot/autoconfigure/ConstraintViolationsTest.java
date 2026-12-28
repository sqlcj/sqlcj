package org.sqlcj.spring.boot.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

import java.net.URL;
import java.net.URLClassLoader;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Proves the cases of {@link ConstraintViolations} that need no database. The
 * names PostgreSQL reports are proven in the starter's PostgreSQL scenarios.
 */
class ConstraintViolationsTest {

    private static final DataAccessException OTHER_DRIVER = new DuplicateKeyException(
        "duplicate",
        new SQLException("duplicate", "23505")
    );

    @Test
    void readsNoNameFromAnotherDriversException() {
        assertNull(ConstraintViolations.constraintName(OTHER_DRIVER));
    }

    @Test
    void readsNoNameWithoutACause() {
        assertNull(ConstraintViolations.constraintName(new DuplicateKeyException("duplicate")));
    }

    /** The class loads and answers in an application without the driver. */
    @Test
    void readsNoNameWithoutTheDriver() throws Exception {
        URL starter = ConstraintViolations.class.getProtectionDomain().getCodeSource().getLocation();

        try (
            FilteredClassLoader withoutDriver = new FilteredClassLoader(
                "org.postgresql",
                ConstraintViolations.class.getName()
            );
            URLClassLoader application = new URLClassLoader(new URL[] { starter }, withoutDriver)
        ) {
            Class<?> type = application.loadClass(ConstraintViolations.class.getName());

            assertNotSame(ConstraintViolations.class, type);
            assertNull(
                type.getMethod("constraintName", DataAccessException.class).invoke(null, OTHER_DRIVER)
            );
        }
    }
}
