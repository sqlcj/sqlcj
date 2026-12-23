package com.example.app;

import com.example.TestDatabase;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.OrdersRow;
import com.example.app.db.rows.UsersRow;
import com.example.config.SqlcjConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Starts the application against PostgreSQL and runs the generated repositories
 * through the beans the staged starter registers.
 *
 * <p>Three steps are checked, in order: a write made through a repository bean
 * outside any transaction is stored; the {@code @Transactional} method that
 * returns normally stores both rows it writes; and the same method, failing at
 * its second write, leaves both counts and the list of users exactly as they
 * were, so Spring rolled the first write back.
 */
class AppTest {

    @Test
    void shouldRunTheGeneratedRepositoriesThroughTheStartersBeans() {
        try (
            TestDatabase database = new TestDatabase();
            ConfigurableApplicationContext context = SpringApplication.run(App.class, database.arguments())
        ) {
            UserRepository userRepository = context.getBean(UserRepository.class);
            OrderRepository orderRepository = context.getBean(OrderRepository.class);
            UserService userService = context.getBean(UserService.class);

            // The configuration of an application without the starter is not in use.
            assertEquals(0, context.getBeanNamesForType(SqlcjConfiguration.class).length);

            UsersRow outside = userRepository.createUser("Ada Lovelace", "ada@example.com");

            assertEquals("Ada Lovelace", outside.name());
            assertEquals(1, userRepository.countUsers(), "users after the untransacted write");
            assertEquals(0, orderRepository.countOrders(), "orders after the untransacted write");

            UsersRow committed = userService.createUserWithOrder(
                "Grace Hopper", "grace@example.com", new BigDecimal("9.99"));

            assertEquals("Grace Hopper", committed.name());
            assertEquals(2, userRepository.countUsers(), "users after the committed transaction");
            assertEquals(1, orderRepository.countOrders(), "orders after the committed transaction");

            List<OrdersRow> orders = orderRepository.listUserOrders(committed.id());

            assertEquals(1, orders.size());
            assertEquals(committed.id(), orders.get(0).userId());
            assertEquals(new BigDecimal("9.99"), orders.get(0).total());

            // NUMERIC(10, 2) does not hold the total, so the second write fails.
            assertThrows(
                DataIntegrityViolationException.class,
                () -> userService.createUserWithOrder(
                    "Alan Turing", "alan@example.com", new BigDecimal("999999999999"))
            );

            assertEquals(List.of(outside, committed), userRepository.listUsers(), "users after the rollback");
            assertEquals(1, orderRepository.countOrders(), "orders after the rollback");

            assertEquals(Optional.empty(), userService.register("Ada", "ada@example.com"));
            assertEquals("Alan Turing", userService.register("Alan Turing", "alan@example.com").orElseThrow().name());
        }
    }
}
