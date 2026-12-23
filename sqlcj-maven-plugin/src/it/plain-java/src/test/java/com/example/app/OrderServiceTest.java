package com.example.app;

import com.example.app.db.enums.OrderStatus;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.OrdersRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.exception.QueryExecutionException;
import org.sqlcj.runtime.exception.TransactionConflictException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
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
        service(transactions, 1, order.id()).payOrderWithRetry(order.id());

        assertEquals(1, transactions.get());

        dataSource.setOptions("-c default_transaction_isolation=serializable");
        orderRepository.setOrderStatus(OrderStatus.OPEN, order.id());
        transactions.set(0);

        OrderService conflictingOnce = service(transactions, 1, order.id());

        conflictingOnce.payOrderWithRetry(order.id());

        assertEquals(2, transactions.get());
        assertEquals(OrderStatus.PAID, orderRepository.getOrder(order.id()).status());

        orderRepository.setOrderStatus(OrderStatus.OPEN, order.id());
        transactions.set(0);

        OrderService conflictingAlways = service(transactions, 3, order.id());

        assertThrows(TransactionConflictException.class, () -> conflictingAlways.payOrderWithRetry(order.id()));
        assertEquals(3, transactions.get());
        assertEquals(OrderStatus.OPEN, orderRepository.getOrder(order.id()).status());
    }

    /** A service whose first transactions each meet a rival write after their read. */
    private OrderService service(AtomicInteger transactions, int conflicts, Long orderId) {
        return new OrderService(new JdbcTransactions(dataSource, connection -> {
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
        }));
    }
}
