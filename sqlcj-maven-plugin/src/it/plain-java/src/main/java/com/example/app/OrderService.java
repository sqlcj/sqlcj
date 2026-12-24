package com.example.app;

import com.example.app.db.enums.OrderStatus;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.OrdersRow;
import com.example.app.db.rows.UsersRow;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.exception.TransactionConflictException;

import java.math.BigDecimal;

public class OrderService {
    private final JdbcTransactions transactions;

    public OrderService(JdbcTransactions transactions) {
        this.transactions = transactions;
    }

    public OrdersRow createUserWithOrder(
        String name,
        String email,
        BigDecimal total
    ) {
        return transactions.inTransaction(transaction -> {
            UserRepository userRepository = new UserRepository(transaction.executor());
            OrderRepository orderRepository =
                new OrderRepository(transaction.executor());
            UsersRow user = userRepository.createUser(name, email);
            return orderRepository.createOrder(user.id(), total);
        });
    }

    public void payOrder(Long id) {
        transactions.useTransaction(transaction -> {
            OrderRepository orderRepository =
                new OrderRepository(transaction.executor());
            if (orderRepository.getOrder(id).status() != OrderStatus.OPEN) {
                throw new IllegalStateException("Order " + id + " is not open");
            }
            orderRepository.setOrderStatus(OrderStatus.PAID, id);
        });
    }

    public void payOrderWithRetry(Long id) {
        for (int attempt = 1;; attempt++) {
            try {
                payOrder(id);
                return;
            } catch (TransactionConflictException e) {
                if (attempt == 3) {
                    throw e;
                }
            }
        }
    }
}
