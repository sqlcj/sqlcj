package org.sqlcj.micronaut;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.sqlcj.runtime.GeneratedRepository;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import jakarta.inject.Named;
import jakarta.inject.Singleton;
import javax.sql.DataSource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts applications and checks which executor and which repositories they
 * get. Each property turns on one declaration an application might add.
 */
class SqlcjFactoryTest {

    private static final QueryExecutor OWN = new JdbcQueryExecutor(h2("own"));
    private static final QueryExecutor ARCHIVE = new JdbcQueryExecutor(h2("archive"));

    @Test
    void shouldRunTheRepositoriesOnTheDefaultDataSource() {
        try (ApplicationContext context = start("data-source")) {
            QueryExecutor executor = context.getBean(NotesRepository.class).executor;

            assertSame(context.getBean(QueryExecutor.class), executor);
            assertEquals(
                List.of("FIRST"),
                executor.queryMany("Notes", "Name", "SELECT DATABASE()", List.of(), row -> row.getString(1))
            );
        }
    }

    @Test
    void shouldDefineNoExecutorWithoutADataSource() {
        try (ApplicationContext context = start("nothing")) {
            assertFalse(context.containsBean(QueryExecutor.class));
        }
    }

    @Test
    void shouldUseTheExecutorThatReplacesIt() {
        try (ApplicationContext context = start("data-source", "replaced-executor")) {
            assertSame(OWN, context.getBean(NotesRepository.class).executor);
        }
    }

    @Test
    void shouldUseTheRepositoryThatReplacesIt() {
        try (ApplicationContext context = start("data-source", "replaced-repository")) {
            assertSame(OWN, context.getBean(NotesRepository.class).executor);
        }
    }

    @Test
    void shouldKeepANamedRepositoryApart() {
        try (ApplicationContext context = start("data-source", "named-repository")) {
            assertNotSame(ARCHIVE, context.getBean(NotesRepository.class).executor);
            assertSame(ARCHIVE, context.getBean(NotesRepository.class, Qualifiers.byName("archive")).executor);
        }
    }

    @Test
    void shouldKeepANamedExecutorApart() {
        try (ApplicationContext context = start("data-source", "named-executor")) {
            assertNotSame(ARCHIVE, context.getBean(NotesRepository.class).executor);
        }
    }

    /** {@code @Replaces} without the qualifier would replace the named one too. */
    @Test
    void shouldKeepANamedExecutorBesideAReplacement() {
        try (ApplicationContext context = start("data-source", "replaced-executor", "named-executor")) {
            assertSame(OWN, context.getBean(QueryExecutor.class));
            assertSame(OWN, context.getBean(NotesRepository.class).executor);
            assertSame(ARCHIVE, context.getBean(QueryExecutor.class, Qualifiers.byName("archive")));
        }
    }

    @Test
    void shouldKeepANamedRepositoryBesideAReplacement() {
        try (ApplicationContext context = start("data-source", "replaced-repository", "named-repository")) {
            assertSame(OWN, context.getBean(NotesRepository.class).executor);
            assertSame(ARCHIVE, context.getBean(NotesRepository.class, Qualifiers.byName("archive")).executor);
        }
    }

    @Test
    void shouldFailTheStartWithAnExecutorItWouldHide() {
        assertStartFails("QueryExecutor", "hidden-executor");
    }

    @Test
    void shouldFailTheStartWithARepositoryItWouldHide() {
        assertStartFails("NotesRepository", "hidden-repository");
    }

    @Test
    void shouldFailTheStartWithASecondPrimaryExecutor() {
        assertStartFails("QueryExecutor", "primary-executor");
    }

    @Test
    void shouldFailTheStartWithASecondPrimaryRepository() {
        assertStartFails("NotesRepository", "primary-repository");
    }

    private static void assertStartFails(String type, String declaration) {
        RuntimeException failure = assertThrows(
            RuntimeException.class,
            () -> start("data-source", declaration).close()
        );
        String message = ("%s declares a %s, but sqlcj already provides one. To use it in place of that one, add "
            + "@Primary and @Replaces(value = %s.class, qualifier = Primary.class). If it is for another database, "
            + "add @Named.").formatted(Declarations.class.getName(), type, type);

        assertTrue(failure.getMessage().contains(message), failure::getMessage);
    }

    private static ApplicationContext start(String... declarations) {
        Map<String, Object> properties = new HashMap<>();

        for (String declaration : declarations) {
            properties.put(declaration, "true");
        }

        return ApplicationContext.run(properties);
    }

    private static DataSource h2(String name) {
        JdbcDataSource dataSource = new JdbcDataSource();

        dataSource.setURL("jdbc:h2:mem:" + name);

        return dataSource;
    }

    /** What the annotation processor makes of a generated repository. */
    @GeneratedRepository
    @Singleton
    @Primary
    static final class NotesRepository {

        private final QueryExecutor executor;

        NotesRepository(QueryExecutor executor) {
            this.executor = executor;
        }
    }

    /** Two data sources, as Micronaut's connection pools define them. */
    @Factory
    static final class Declarations {

        @Singleton
        @Primary
        @Requires(property = "data-source")
        DataSource first() {
            return h2("first");
        }

        @Singleton
        @Named("second")
        @Requires(property = "data-source")
        DataSource second() {
            return h2("second");
        }

        @Singleton
        @Primary
        @Replaces(value = QueryExecutor.class, qualifier = Primary.class)
        @Requires(property = "replaced-executor")
        QueryExecutor replacedExecutor() {
            return OWN;
        }

        @Singleton
        @Named("archive")
        @Requires(property = "named-executor")
        QueryExecutor namedExecutor() {
            return ARCHIVE;
        }

        @Singleton
        @Requires(property = "hidden-executor")
        QueryExecutor hiddenExecutor() {
            return OWN;
        }

        @Singleton
        @Primary
        @Requires(property = "primary-executor")
        QueryExecutor primaryExecutor() {
            return OWN;
        }

        @Singleton
        @Primary
        @Replaces(value = NotesRepository.class, qualifier = Primary.class)
        @Requires(property = "replaced-repository")
        NotesRepository replacedRepository() {
            return new NotesRepository(OWN);
        }

        @Singleton
        @Named("archive")
        @Requires(property = "named-repository")
        NotesRepository namedRepository() {
            return new NotesRepository(ARCHIVE);
        }

        @Singleton
        @Requires(property = "hidden-repository")
        NotesRepository hiddenRepository() {
            return new NotesRepository(OWN);
        }

        @Singleton
        @Primary
        @Requires(property = "primary-repository")
        NotesRepository primaryRepository() {
            return new NotesRepository(OWN);
        }
    }
}
