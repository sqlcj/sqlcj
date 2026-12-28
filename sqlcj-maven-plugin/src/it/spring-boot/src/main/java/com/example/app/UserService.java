package com.example.app;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.sqlcj.spring.boot.autoconfigure.ConstraintViolations;

import java.math.BigDecimal;
import java.util.Optional;

@Service
public class UserService {
    private final UserRepository userRepository;
    private final OrderRepository orderRepository;

    public UserService(
        UserRepository userRepository,
        OrderRepository orderRepository
    ) {
        this.userRepository = userRepository;
        this.orderRepository = orderRepository;
    }

    @Transactional
    public UsersRow createUserWithOrder(
        String name,
        String email,
        BigDecimal total
    ) {
        UsersRow user = userRepository.createUser(name, email);
        orderRepository.createOrder(user.id(), total);
        return user;
    }

    public Optional<UsersRow> register(String name, String email) {
        try {
            return Optional.of(userRepository.createUser(name, email));
        } catch (DuplicateKeyException e) {
            if ("users_email_key".equals(ConstraintViolations.constraintName(e))) {
                return Optional.empty();
            }
            throw e;
        }
    }
}
