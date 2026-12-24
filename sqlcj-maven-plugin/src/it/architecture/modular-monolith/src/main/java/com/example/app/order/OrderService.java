package com.example.app.order;

import com.example.app.order.db.repositories.OrderRepository;
import com.example.app.order.db.rows.OrdersRow;
import com.example.app.user.UserService;

import java.math.BigDecimal;

public class OrderService {
    private final OrderRepository orderRepository;
    private final UserService userService;

    public OrderService(OrderRepository orderRepository, UserService userService) {
        this.orderRepository = orderRepository;
        this.userService = userService;
    }

    public OrdersRow createOrder(String email, BigDecimal total) {
        long userId = userService.getIdByEmail(email);
        return orderRepository.createOrder(userId, total);
    }
}
