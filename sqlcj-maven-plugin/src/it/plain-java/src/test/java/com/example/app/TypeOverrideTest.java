package com.example.app;

import com.example.app.account.db.repositories.UserRepository;
import com.example.app.account.db.rows.OrdersRow;
import com.example.app.account.db.rows.UsersRow;
import org.junit.jupiter.api.Test;
import org.sqlcj.runtime.JdbcQueryExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Runs the repository the second execution of the sqlcj Maven plugin generated
 * from {@code sqlcj-overrides.yaml} against PostgreSQL, through the converters
 * in this project's own sources.
 */
class TypeOverrideTest {

    @Test
    void shouldReadAndBindTheApplicationsTypes() throws Exception {
        UserRepository userRepository = new UserRepository(new JdbcQueryExecutor(TestDatabase.empty()));

        userRepository.createUser("Ada Lovelace", "ada@example.com");

        UsersRow user = userRepository.getUser(new UserId(1));
        UserId id = user.id();

        assertEquals(new UserId(1), id);

        UserId grace = userRepository.createUser("Grace Hopper", "grace@example.com").id();
        UserId alan = userRepository.createUser("Alan Turing", "alan@example.com").id();

        JsonNode details = JsonMapper.shared().readTree("{\"gift\": true}");
        OrdersRow order = userRepository.createOrder(id, new BigDecimal("9.99"), details);
        OrdersRow plain = userRepository.createOrder(grace, BigDecimal.TEN, null);

        userRepository.createOrder(alan, BigDecimal.ONE, null);

        assertEquals(id, order.userId());
        assertEquals(details, order.details());
        assertEquals(grace, plain.userId());
        assertNull(plain.details());
        assertEquals(
            List.of(order.id(), plain.id()),
            userRepository.listOrdersByUsers(List.of(id, grace)).stream().map(OrdersRow::id).toList()
        );
    }
}
