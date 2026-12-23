package com.example.config;

import com.example.TestDatabase;
import com.example.app.UserService;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.spring.boot.autoconfigure.SqlcjAutoConfiguration;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Runs the same service without the starter's auto-configuration, over the
 * executor and the repositories {@link SqlcjConfiguration} declares, and checks
 * that a generated write is rolled back with Spring's transaction and that a
 * failure arrives as Spring's own exception.
 */
class SqlcjConfigurationTest {

    @EnableAutoConfiguration(exclude = SqlcjAutoConfiguration.class)
    @Import({SqlcjConfiguration.class, UserService.class})
    static class WithoutTheStarter {
    }

    @Test
    void shouldJoinSpringsTransactionsAndTranslateExceptions() {
        try (
            TestDatabase database = new TestDatabase();
            ConfigurableApplicationContext context = SpringApplication.run(
                WithoutTheStarter.class, database.arguments())
        ) {
            UserRepository userRepository = context.getBean(UserRepository.class);
            OrderRepository orderRepository = context.getBean(OrderRepository.class);
            UserService userService = context.getBean(UserService.class);

            assertEquals(0, context.getBeanNamesForType(SqlcjAutoConfiguration.class).length);
            assertArrayEquals(new String[] {"queryExecutor"}, context.getBeanNamesForType(QueryExecutor.class));

            UsersRow ada = userService.createUserWithOrder(
                "Ada Lovelace", "ada@example.com", new BigDecimal("9.99"));

            assertEquals(List.of(ada), userRepository.listUsers());
            assertEquals(1, orderRepository.countOrders());

            assertThrows(
                DataIntegrityViolationException.class,
                () -> userService.createUserWithOrder(
                    "Grace Hopper", "grace@example.com", new BigDecimal("999999999999"))
            );

            assertEquals(List.of(ada), userRepository.listUsers(), "users after the rollback");
            assertEquals(1, orderRepository.countOrders(), "orders after the rollback");

            assertThrows(
                DuplicateKeyException.class,
                () -> userRepository.createUser("Ada", "ada@example.com")
            );
            assertEquals(Optional.empty(), userService.register("Ada", "ada@example.com"));
        }
    }
}
