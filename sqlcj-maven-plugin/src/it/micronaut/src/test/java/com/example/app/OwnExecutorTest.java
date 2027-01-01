package com.example.app;

import com.example.app.db.repositories.UserRepository;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the generated repositories on an executor the application declares,
 * beside a named one. Micronaut must not use the first for the name too.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OwnExecutorTest implements TestPropertyProvider {

    /** The name of the executor of each call. */
    private static final List<String> CALLS = new CopyOnWriteArrayList<>();

    @Inject
    UserRepository userRepository;

    @Inject
    @Named("archive")
    UserRepository archiveRepository;

    @Inject
    TransactionRunner runner;

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = new HashMap<>(TestDatabase.start());

        properties.put("own-executors", "true");

        return properties;
    }

    @Test
    void shouldUseEachExecutorOfTheApplicationForItsRepository() {
        // Micronaut calls the executors too when it creates the beans.
        CALLS.clear();

        runner.inTransaction(userRepository::countNotes);
        assertEquals(List.of("own"), CALLS);

        runner.inTransaction(archiveRepository::countNotes);
        assertEquals(List.of("own", "archive"), CALLS);
    }

    @Factory
    @Requires(property = "own-executors")
    static class OwnExecutors {

        @Singleton
        @Primary
        @Replaces(value = QueryExecutor.class, qualifier = Primary.class)
        QueryExecutor own(DataSource dataSource) {
            return recording("own", dataSource);
        }

        @Singleton
        @Named("archive")
        QueryExecutor archive(DataSource dataSource) {
            return recording("archive", dataSource);
        }

        @Singleton
        @Named("archive")
        UserRepository archiveRepository(@Named("archive") QueryExecutor executor) {
            return new UserRepository(executor);
        }

        private static QueryExecutor recording(String name, DataSource dataSource) {
            QueryExecutor executor = new JdbcQueryExecutor(dataSource);

            return (QueryExecutor) Proxy.newProxyInstance(
                QueryExecutor.class.getClassLoader(),
                new Class<?>[]{QueryExecutor.class},
                (proxy, method, arguments) -> {
                    CALLS.add(name);

                    return method.invoke(executor, arguments);
                }
            );
        }
    }
}
