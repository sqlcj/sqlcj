package com.example.app;

import com.example.app.db.enums.OrderStatus;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.OrdersRow;
import com.example.app.db.rows.UsersRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.IsolationLevel;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.exception.QueryExecutionException;
import org.sqlcj.runtime.exception.TransactionConflictException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Runs the transactions guide's service, and a real conflict, on PostgreSQL. */
class OrderServiceTest {

    private PGSimpleDataSource dataSource;

    private UserRepository userRepository;

    private OrderRepository orderRepository;

    @BeforeEach
    void emptyDatabase() throws Exception {
        dataSource = TestDatabase.empty();
        userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
        orderRepository = new OrderRepository(new JdbcQueryExecutor(dataSource));
    }

    @Test
    void shouldStoreBothRowsOrNone() {
        OrderService orderService = new OrderService(new JdbcTransactions(dataSource));

        OrdersRow order = orderService.createUserWithOrder(
            "Ada Lovelace", "ada@example.com", new BigDecimal("9.99"));

        assertEquals(order, orderRepository.getOrder(order.id()));
        assertEquals(1, userRepository.listUsers().size());

        // NUMERIC(10, 2) does not hold the total, so the user is not stored either.
        assertThrows(QueryExecutionException.class, () -> orderService.createUserWithOrder(
            "Grace Hopper", "grace@example.com", new BigDecimal("999999999999")));
        assertEquals(1, userRepository.listUsers().size());
    }

    @Test
    void shouldRethrowTheCallbacksOwnException() {
        OrderService orderService = new OrderService(new JdbcTransactions(dataSource));
        OrdersRow order = orderService.createUserWithOrder("Ada Lovelace", "ada@example.com", BigDecimal.TEN);

        orderService.payOrder(order.id());

        assertEquals(OrderStatus.PAID, orderRepository.getOrder(order.id()).status());
        assertThrows(IllegalStateException.class, () -> orderService.payOrder(order.id()));
    }

    @Test
    void shouldRunATransactionAgainAfterAConflict() {
        userRepository.createUser("Ada Lovelace", "ada@example.com");
        OrdersRow order = orderRepository.createOrder(1L, BigDecimal.TEN);

        AtomicInteger transactions = new AtomicInteger();

        // By default, PostgreSQL reports no conflict if another transaction
        // changes the order between the read and the write.
        new OrderService(conflicting(transactions, 1, order.id())).payOrderWithRetry(order.id());

        assertEquals(1, transactions.get());

        orderRepository.setOrderStatus(OrderStatus.OPEN, order.id());
        transactions.set(0);

        OrderService conflictingOnce = new OrderService(
            conflicting(transactions, 1, order.id()).withIsolation(IsolationLevel.SERIALIZABLE));

        conflictingOnce.payOrderWithRetry(order.id());

        assertEquals(2, transactions.get());
        assertEquals(OrderStatus.PAID, orderRepository.getOrder(order.id()).status());

        orderRepository.setOrderStatus(OrderStatus.OPEN, order.id());
        transactions.set(0);

        OrderService conflictingAlways = new OrderService(
            conflicting(transactions, 3, order.id()).withIsolation(IsolationLevel.SERIALIZABLE));

        assertThrows(TransactionConflictException.class, () -> conflictingAlways.payOrderWithRetry(order.id()));
        assertEquals(3, transactions.get());
        assertEquals(OrderStatus.OPEN, orderRepository.getOrder(order.id()).status());
    }

    @Test
    void shouldPayAnOrderInASerializableTransaction() {
        userRepository.createUser("Ada Lovelace", "ada@example.com");
        OrdersRow order = orderRepository.createOrder(1L, BigDecimal.TEN);

        OrderService orderService = new OrderService(
            new JdbcTransactions(dataSource).withIsolation(IsolationLevel.SERIALIZABLE)
        );

        orderService.payOrderWithRetry(order.id());

        assertEquals(OrderStatus.PAID, orderRepository.getOrder(order.id()).status());
    }

    @Test
    void shouldRefuseAWriteInAReadOnlyTransaction() {
        userRepository.createUser("Ada Lovelace", "ada@example.com");

        JdbcTransactions reports = new JdbcTransactions(dataSource)
            .withIsolation(IsolationLevel.REPEATABLE_READ)
            .readOnly();

        List<UsersRow> users = reports.inTransaction(transaction ->
            new UserRepository(transaction.executor()).listUsers());

        assertEquals(1, users.size());

        QueryExecutionException failure = assertThrows(QueryExecutionException.class, () ->
            reports.useTransaction(transaction ->
                new UserRepository(transaction.executor()).createUser("Grace Hopper", "grace@example.com")));

        assertEquals("25006", failure.sqlState());
        assertEquals(1, userRepository.listUsers().size());
    }

    /** Transactions of which the first ones each meet a rival write after their read. */
    private JdbcTransactions conflicting(AtomicInteger transactions, int conflicts, Long orderId) {
        return new JdbcTransactions(dataSource, connection -> {
            QueryExecutor executor = new JdbcQueryExecutor(connection);
            boolean conflicting = transactions.incrementAndGet() <= conflicts;

            return (QueryExecutor) Proxy.newProxyInstance(
                QueryExecutor.class.getClassLoader(),
                new Class<?>[] {QueryExecutor.class},
                (proxy, method, arguments) -> {
                    if (conflicting && method.getName().equals("execute")) {
                        orderRepository.setOrderStatus(OrderStatus.OPEN, orderId);
                    }

                    try {
                        return method.invoke(executor, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
            );
        });
    }
}
