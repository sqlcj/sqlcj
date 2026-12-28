package com.example.app;

import com.example.app.TestDatabase.Stored;
import com.example.app.TransactionRunner.Failure;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.repositories.UserRepository.InsertUsersParams;
import com.example.app.db.rows.UsersRow;
import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.sqlcj.runtime.exception.QueryExecutionException;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the generated repositories in the transactions of Micronaut, against
 * PostgreSQL.
 *
 * <p>{@link TestDatabase#stored()} counts rows over a connection of its own, so
 * it sees only what is committed.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AppTest implements TestPropertyProvider {

    private static final BigDecimal TOTAL = new BigDecimal("9.99");

    /** NUMERIC(10, 2) does not hold it, so the database rejects the order. */
    private static final BigDecimal TOO_LARGE = new BigDecimal("999999999999");

    @Inject
    UserService userService;

    @Inject
    UserRepository userRepository;

    @Inject
    OrderRepository orderRepository;

    @Inject
    TransactionRunner runner;

    @Inject
    DataSource dataSource;

    @Override
    public Map<String, String> getProperties() {
        return TestDatabase.start();
    }

    @BeforeEach
    void empty() {
        TestDatabase.empty();
    }

    @Test
    void shouldStoreTheWritesOfAMethodThatEndsNormally() {
        userService.createUserWithOrder("Ada", "ada@example.com", TOTAL);

        assertEquals(new Stored(1, 1, 0), TestDatabase.stored());
    }

    @Test
    void shouldUndoTheWritesOfAMethodThatFails() {
        assertThrows(Failure.class, () -> runner.inTransaction(this::writeTwiceAndFail));
        assertEquals(new Stored(0, 0, 0), TestDatabase.stored());

        assertThrows(
            QueryExecutionException.class,
            () -> userService.createUserWithOrder("Ada", "ada@example.com", TOO_LARGE)
        );
        assertEquals(new Stored(0, 0, 0), TestDatabase.stored());

        // The same writes stay without the transaction.
        assertThrows(Failure.class, () -> runner.withoutTransaction(this::writeTwiceAndFail));
        assertEquals(new Stored(1, 1, 0), TestDatabase.stored());
    }

    @Test
    void shouldReadItsOwnWrites() {
        runner.inTransaction(() -> {
            UsersRow user = userRepository.createUser("Ada", "ada@example.com");

            assertEquals(Optional.of(user), userRepository.findUserByEmail("ada@example.com"));
            assertEquals(new Stored(0, 0, 0), TestDatabase.stored());

            return user;
        });
    }

    /** A batch commits on its own only outside a transaction. */
    @Test
    void shouldUndoABatchAfterALaterFailure() {
        assertThrows(Failure.class, () -> runner.inTransaction(this::writeABatchAndFail));
        assertEquals(new Stored(0, 0, 0), TestDatabase.stored());

        assertThrows(Failure.class, () -> runner.withoutTransaction(this::writeABatchAndFail));
        assertEquals(new Stored(2, 0, 0), TestDatabase.stored());
    }

    @Test
    void shouldReportAValueThatExists() {
        assertTrue(userService.register("Ada", "ada@example.com").isPresent());
        assertTrue(userService.register("Ada", "ada@example.com").isEmpty());
        assertEquals(new Stored(1, 0, 0), TestDatabase.stored());
    }

    @Test
    void shouldGiveBackEveryConnectionAfterFailures() throws SQLException {
        for (int i = 0; i < 20; i++) {
            assertThrows(Failure.class, () -> runner.inTransaction(this::writeTwiceAndFail));
            assertThrows(Failure.class, () -> runner.inTransaction(this::writeABatchAndFail));
            assertThrows(
                QueryExecutionException.class,
                () -> userService.createUserWithOrder("Ada", "ada@example.com", TOO_LARGE)
            );
        }

        List<Connection> connections = new ArrayList<>();

        try {
            for (int i = 0; i < TestDatabase.POOL_SIZE; i++) {
                connections.add(DelegatingDataSource.unwrapDataSource(dataSource).getConnection());
            }
        } finally {
            for (Connection connection : connections) {
                connection.close();
            }
        }
    }

    private Void writeTwiceAndFail() {
        UsersRow user = userRepository.createUser("Ada", "ada@example.com");

        orderRepository.createOrder(user.id(), TOTAL);

        throw new Failure();
    }

    private Void writeABatchAndFail() {
        userRepository.insertUsers(List.of(
            new InsertUsersParams("Ada", "ada@example.com"),
            new InsertUsersParams("Alan", "alan@example.com")
        ));

        throw new Failure();
    }
}
