package com.example.app;

import com.example.app.db.enums.OrderStatus;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.repositories.UserRepository.CountOrdersByUserResult;
import com.example.app.db.repositories.UserRepository.Filter;
import com.example.app.db.repositories.UserRepository.InsertUsersParams;
import com.example.app.db.repositories.UserRepository.ListUsersWithOrdersResult;
import com.example.app.db.repositories.UserRepository.Page;
import com.example.app.db.rows.OrdersRow;
import com.example.app.db.rows.UsersRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.exception.NotNullViolationException;
import org.sqlcj.runtime.exception.QueryCardinalityException;
import org.sqlcj.runtime.exception.UniqueViolationException;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the calls that the guides on queries, filters, and writes show, and the
 * repositories of the three packages the sqlcj Maven plugin generated from this
 * project's {@code sqlcj.yaml}, against PostgreSQL.
 */
class QueriesTest {

    private JdbcQueryExecutor executor;

    private UserRepository userRepository;

    private OrderRepository orderRepository;

    private UsersRow ada;

    private UsersRow grace;

    @BeforeEach
    void createUsers() throws Exception {
        executor = new JdbcQueryExecutor(TestDatabase.empty());
        userRepository = new UserRepository(executor);
        orderRepository = new OrderRepository(executor);
        ada = userRepository.createUser("Ada Lovelace", "ada@example.com");
        grace = userRepository.createUser("Grace Hopper", "grace@example.com");
    }

    @Test
    void shouldReadRows() {
        UsersRow user = userRepository.getUser(1L);
        Optional<UsersRow> found = userRepository.findUserByEmail("ada@example.com");
        List<UsersRow> users = userRepository.listUsers();
        List<String> emails = userRepository.listEmails();

        assertEquals(ada, user);
        assertEquals(Optional.of(ada), found);
        assertEquals(List.of(ada, grace), users);
        assertEquals(List.of("ada@example.com", "grace@example.com"), emails);
        assertThrows(QueryCardinalityException.class, () -> userRepository.getUser(-1L));
        assertEquals(
            Optional.empty(),
            userRepository.findUserByEmail("nobody@example.com")
        );
        assertEquals(List.of(grace), userRepository.listUsersByIds(List.of(grace.id(), -1L)));
        assertEquals(List.of(), userRepository.listUsersByIds(List.of()));
    }

    @Test
    void shouldNameTheConstraintOfADuplicateEmail() throws Exception {
        DataSource dataSource = TestDatabase.empty();
        JdbcQueryExecutor executor = new JdbcQueryExecutor(
            dataSource,
            e -> e instanceof PSQLException p && p.getServerErrorMessage() != null
                ? p.getServerErrorMessage().getConstraint()
                : null
        );
        UserRepository userRepository = new UserRepository(executor);
        boolean emailTaken = false;

        userRepository.createUser("Alan Turing", "alan@example.com");

        try {
            userRepository.createUser("Alan", "alan@example.com");
        } catch (UniqueViolationException e) {
            if (!"users_email_key".equals(e.constraintName())) {
                throw e;
            }
            emailTaken = true;
        }

        assertTrue(emailTaken);
    }

    @Test
    void shouldReadJoinedRows() {
        OrdersRow order = orderRepository.createOrder(ada.id(), new BigDecimal("9.99"));

        for (CountOrdersByUserResult result : userRepository.countOrdersByUser()) {
            System.out.println(result.name() + ": " + result.orders());
        }

        assertEquals(
            List.of(new CountOrdersByUserResult("Ada Lovelace", 1L), new CountOrdersByUserResult("Grace Hopper", 0L)),
            userRepository.countOrdersByUser()
        );
        assertEquals(
            List.of(new ListUsersWithOrdersResult(ada, order), new ListUsersWithOrdersResult(grace, null)),
            userRepository.listUsersWithOrders()
        );
    }

    @Test
    void shouldFilterOnlyByWhatIsGiven() {
        List<UsersRow> matching = userRepository.findUsersByName("love");
        List<UsersRow> all = userRepository.findUsersByName(null);

        assertEquals(List.of(ada), matching);
        assertEquals(List.of(ada, grace), all);

        List<UsersRow> chosen = userRepository.listUsersByNames(
            List.of("Ada Lovelace", "Grace Hopper")
        );

        assertEquals(List.of(ada, grace), chosen);
        assertEquals(List.of(grace), userRepository.listUsersByNames(List.of("Grace Hopper", "Nobody")));
        assertEquals(List.of(ada, grace), userRepository.listUsersByNames(null));
        assertEquals(List.of(), userRepository.listUsersByNames(List.of()));
    }

    @Test
    void shouldFilterSortAndPageUsers() throws Exception {
        UsersRow ada = addUser("Ada", 36);
        UsersRow alan = addUser("Alan", 41);
        UsersRow young = addUser("Ada", 20);

        List<UsersRow> youngestFirst = userRepository.listUsersSorted("age");
        List<UsersRow> secondPage = userRepository.listUsersByPage(new Page(2, 2));

        assertEquals(List.of(young, ada, alan), youngestFirst.subList(0, 3));
        assertEquals("Ada", userRepository.listUsersSorted("name").get(0).name());
        assertEquals(1L, userRepository.listUsersSorted("unknown").get(0).id());
        assertThrows(NullPointerException.class, () -> userRepository.listUsersSorted(null));
        assertEquals(List.of(ada, alan), secondPage);

        String name = "Ada";
        String email = null;
        Integer age = 36;

        List<UsersRow> users = userRepository.searchUsers(
            name,
            email,
            age,
            new Page(20, 0)
        );

        assertEquals(List.of(ada), users);
        assertEquals(List.of(alan), userRepository.searchUsers(null, alan.email(), null, new Page(20, 0)));
        assertEquals(5, userRepository.searchUsers(null, null, null, new Page(20, 0)).size());
    }

    @Test
    void shouldCountWithTheFiltersOfTheSearch() throws Exception {
        UsersRow ada = addUser("Ada", 36);

        addUser("Ada", 12);
        addUser("Alan", 41);

        String name = "Ada";
        String email = null;
        Integer age = 36;

        Filter filter = new Filter(name, email, age);
        List<UsersRow> users = userRepository.listMatchingUsers(
            filter,
            new Page(20, 0)
        );
        long total = userRepository.countMatchingUsers(filter);

        assertEquals(List.of(ada), users);
        assertEquals(1, total);

        Filter everything = new Filter(null, null, null);

        assertEquals(1, userRepository.listMatchingUsers(everything, new Page(1, 0)).size());
        assertEquals(5, userRepository.countMatchingUsers(everything));
    }

    @Test
    void shouldWriteSingleRows() {
        UsersRow user = userRepository.createUser("Alan Turing", "alan@example.com");
        int renamed = userRepository.renameUser("Alan M. Turing", user.id());
        UsersRow saved = userRepository.saveUser("Alan", "alan@example.com");

        assertNotNull(user.createdAt());
        assertEquals(1, renamed);
        assertEquals(0, userRepository.renameUser("Nobody", -1L));
        assertEquals(new UsersRow(user.id(), "Alan", user.email(), user.createdAt(), null), saved);

        OrdersRow order = orderRepository.createOrder(user.id(), new BigDecimal("9.99"));

        assertEquals(OrderStatus.OPEN, order.status());
        assertNull(order.updatedAt());
        assertEquals(1, orderRepository.setOrderStatus(OrderStatus.PAID, order.id()));
        assertEquals(OrderStatus.PAID, orderRepository.getOrder(order.id()).status());
        assertNotNull(orderRepository.getOrder(order.id()).updatedAt());
        assertEquals(1, orderRepository.deleteOrder(order.id()));
        assertEquals(0, orderRepository.deleteOrder(order.id()));

        int deleted = userRepository.deleteUser(user.id());

        assertEquals(1, deleted);
        assertEquals(0, userRepository.deleteUser(user.id()));
    }

    @Test
    void shouldWriteManyRows() {
        int[] counts = userRepository.insertUsers(List.of(
            new InsertUsersParams("Alan Turing", "alan@example.com"),
            new InsertUsersParams("Edsger Dijkstra", "edsger@example.com")
        ));

        int count = userRepository.importUsers(
            List.of("Barbara Liskov", "Donald Knuth"),
            List.of("barbara@example.com", "donald@example.com")
        );

        assertArrayEquals(new int[] {1, 1}, counts);
        assertEquals(2, count);
        assertEquals(6, userRepository.listUsers().size());

        // A failed row stores none of either form.
        assertThrows(UniqueViolationException.class, () -> userRepository.insertUsers(List.of(
            new InsertUsersParams("New", "new@example.com"),
            new InsertUsersParams("Ada", "ada@example.com"))));
        assertThrows(UniqueViolationException.class, () -> userRepository.importUsers(
            List.of("New", "Ada"),
            List.of("new@example.com", "ada@example.com")));

        // A shorter list, and a null element, become a NULL that the table rejects.
        assertThrows(NotNullViolationException.class, () -> userRepository.importUsers(
            List.of("New", "Newer"),
            List.of("new@example.com")));
        assertThrows(NotNullViolationException.class, () -> userRepository.importUsers(
            List.of("New"),
            Arrays.asList((String) null)));
        assertThrows(NullPointerException.class, () -> new InsertUsersParams("New", null));
        assertEquals(6, userRepository.listUsers().size());
    }

    /**
     * The equally named repositories of the two other packages run beside the
     * first ones, each over its own package's row record and enum.
     */
    @Test
    void shouldRunTheRepositoriesOfTheOtherPackages() {
        var adminUserRepository = new com.example.app.admin.db.repositories.UserRepository(executor);
        var billingOrderRepository = new com.example.app.billing.db.repositories.OrderRepository(executor);

        List<com.example.app.admin.db.rows.UsersRow> page = adminUserRepository.listUserPage(1, 1);

        assertEquals(1, page.size());
        assertEquals(grace.id(), page.get(0).id());
        assertEquals(1, adminUserRepository.replaceUserEmail(ada.id(), "lovelace@example.com"));
        assertTrue(userRepository.findUserByEmail("lovelace@example.com").isPresent());
        assertEquals(2, adminUserRepository.countUsers());

        com.example.app.billing.db.rows.OrdersRow order = billingOrderRepository.createDetailedOrder(
            ada.id(),
            new BigDecimal("9.99"),
            com.example.app.billing.db.enums.OrderStatus.PAID,
            List.of("gift", "express"),
            "{\"box\": 1}"
        );

        assertEquals(com.example.app.billing.db.enums.OrderStatus.PAID, order.status());
        assertEquals(List.of("gift", "express"), order.tags());
        assertEquals("{\"box\": 1}", order.details());
        assertEquals(
            List.of(2L, 3L),
            billingOrderRepository.importOrders(
                List.of(ada.id(), grace.id()),
                List.of(BigDecimal.ONE, BigDecimal.TEN)
            )
        );
    }

    /** Adds a user with an age, which the guides' own insert does not write. */
    private UsersRow addUser(String name, int age) {
        UsersRow user = userRepository.createUser(name, name + age + "@example.com");

        executor.execute("Test", "SetAge", "UPDATE users SET age = ? WHERE id = ?", List.of(age, user.id()));

        return userRepository.getUser(user.id());
    }
}
