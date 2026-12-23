package com.example.order;

import com.example.order.db.repositories.OrderRepository;
import com.example.order.db.rows.OrdersRow;

import java.math.BigDecimal;

public class OrderService {
    private final OrderRepository orderRepository;
    private final UserClient userClient;

    public OrderService(OrderRepository orderRepository, UserClient userClient) {
        this.orderRepository = orderRepository;
        this.userClient = userClient;
    }

    public OrdersRow createOrder(long userId, BigDecimal total) {
        if (!userClient.userExists(userId)) {
            throw new IllegalArgumentException("No user has the ID " + userId);
        }
        return orderRepository.createOrder(userId, total);
    }
}
