package com.example.app;

import com.example.app.TestDatabase.Stored;
import com.example.app.TransactionRunner.Failure;
import com.example.app.db.repositories.UserRepository;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Writes entities and generated rows in one transaction. */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JpaTest implements TestPropertyProvider {

    @Inject
    UserRepository userRepository;

    @Inject
    TransactionRunner runner;

    @Inject
    EntityManager entityManager;

    @Override
    public Map<String, String> getProperties() {
        return TestDatabase.start();
    }

    @BeforeEach
    void empty() {
        TestDatabase.empty();
    }

    @Test
    void shouldStoreAnEntityAndARowTogether() {
        runner.inTransaction(() -> {
            entityManager.persist(new Note("Hello"));
            entityManager.flush();

            assertEquals(1, userRepository.countNotes());

            return userRepository.createUser("Ada", "ada@example.com");
        });

        assertEquals(new Stored(1, 0, 1), TestDatabase.stored());
    }

    @Test
    void shouldUndoAnEntityAndARowTogether() {
        assertThrows(Failure.class, () -> runner.inTransaction(() -> {
            entityManager.persist(new Note("Hello"));
            entityManager.flush();

            userRepository.createUser("Ada", "ada@example.com");

            throw new Failure();
        }));

        assertEquals(new Stored(0, 0, 0), TestDatabase.stored());
    }
}
