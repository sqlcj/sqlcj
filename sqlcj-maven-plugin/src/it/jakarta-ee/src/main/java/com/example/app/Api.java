package com.example.app;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.repositories.UserRepository.InsertUsersParams;
import com.example.app.db.rows.UsersRow;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Application;

import java.math.BigDecimal;
import java.util.List;

/** Runs one scenario of the tests and answers with what the caller saw. */
@Path("{scenario}")
@ApplicationScoped
public class Api {

    private static final BigDecimal TOTAL = new BigDecimal("9.99");

    /** NUMERIC(10, 2) does not hold it, so the database rejects the order. */
    private static final BigDecimal TOO_LARGE = new BigDecimal("999999999999");

    @Inject
    private UserService userService;

    @Inject
    private Instance<UserRepository> userRepository;

    @Inject
    private Work work;

    @POST
    public String run(@PathParam("scenario") String scenario) {
        try {
            return switch (scenario) {
                case "order" -> userService.createUserWithOrder("Ada", "ada@example.com", TOTAL).name();
                case "rejected-order" -> userService.createUserWithOrder("Ada", "ada@example.com", TOO_LARGE).name();
                case "register" -> String.valueOf(userService.register("Ada", "ada@example.com").isPresent());
                case "writes-in-transaction" -> work.inTransaction(false);
                case "writes-without-transaction" -> work.withoutTransaction(false);
                case "batch-in-transaction" -> work.inTransaction(true);
                case "batch-without-transaction" -> work.withoutTransaction(true);
                case "committed-batch" -> work.commitABatch();
                case "batch-after-write" -> work.batchAfterAWrite(false);
                case "failed-batch-after-write" -> work.batchAfterAWrite(true);
                case "jpa" -> work.besideJpa(false);
                case "failed-jpa" -> work.besideJpa(true);
                case "one-instance" -> String.valueOf(userRepository.get() == userRepository.get());
                default -> throw new IllegalArgumentException(scenario);
            };
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
        }
    }

    @ApplicationPath("/api")
    public static class Root extends Application {
    }

    /** What the work throws to make its method fail. */
    static final class Failure extends RuntimeException {
    }

    @ApplicationScoped
    public static class Work {

        @Inject
        private UserRepository userRepository;

        @Inject
        private OrderRepository orderRepository;

        @PersistenceContext
        private EntityManager entityManager;

        @Transactional
        public String inTransaction(boolean batch) {
            return writeAndFail(batch);
        }

        public String withoutTransaction(boolean batch) {
            return writeAndFail(batch);
        }

        @Transactional
        public String commitABatch() {
            return String.valueOf(insertTwoUsers());
        }

        @Transactional
        public String batchAfterAWrite(boolean fail) {
            UsersRow user = userRepository.createUser("Grace", "grace@example.com");

            orderRepository.createOrder(user.id(), TOTAL);

            int inserted = insertTwoUsers();

            if (fail) {
                throw new Failure();
            }

            return String.valueOf(inserted);
        }

        /** Answers with the number of notes that the generated query saw. */
        @Transactional
        public String besideJpa(boolean fail) {
            entityManager.persist(new Note("Hello"));
            entityManager.flush();

            long notes = userRepository.countNotes();

            userRepository.createUser("Ada", "ada@example.com");

            if (fail) {
                throw new Failure();
            }

            return String.valueOf(notes);
        }

        private String writeAndFail(boolean batch) {
            if (batch) {
                insertTwoUsers();
            } else {
                UsersRow user = userRepository.createUser("Ada", "ada@example.com");

                orderRepository.createOrder(user.id(), TOTAL);
            }

            throw new Failure();
        }

        private int insertTwoUsers() {
            return userRepository.insertUsers(List.of(
                new InsertUsersParams("Ada", "ada@example.com"),
                new InsertUsersParams("Alan", "alan@example.com")
            )).length;
        }
    }
}
