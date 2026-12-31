package com.example.app;

import com.example.app.db.repositories.UserRepository;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the generated repositories on an executor the application declares.
 * Quarkus must not remove it, although no class of the application injects it.
 */
@QuarkusTest
@QuarkusTestResource(TestDatabase.class)
@TestProfile(OwnExecutorTest.Profile.class)
class OwnExecutorTest {

    private static final AtomicInteger CALLS = new AtomicInteger();

    @Inject
    UserRepository userRepository;

    @Test
    void shouldUseTheExecutorOfTheApplication() {
        CALLS.set(0);
        userRepository.countNotes();

        assertEquals(1, CALLS.get());
    }

    public static class Profile implements QuarkusTestProfile {

        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(OwnExecutor.class);
        }
    }

    @Alternative
    @Singleton
    public static class OwnExecutor {

        @Produces
        @Singleton
        QueryExecutor queryExecutor(DataSource dataSource) {
            QueryExecutor executor = new JdbcQueryExecutor(dataSource);

            return (QueryExecutor) Proxy.newProxyInstance(
                QueryExecutor.class.getClassLoader(),
                new Class<?>[]{QueryExecutor.class},
                (proxy, method, arguments) -> {
                    CALLS.incrementAndGet();

                    return method.invoke(executor, arguments);
                }
            );
        }
    }
}
