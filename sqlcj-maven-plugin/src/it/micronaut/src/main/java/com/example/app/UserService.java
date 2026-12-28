package com.example.app;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import io.micronaut.data.connection.annotation.Connectable;
import jakarta.inject.Singleton;
import jakarta.transaction.Transactional;
import org.sqlcj.runtime.exception.UniqueViolationException;

import java.math.BigDecimal;
import java.util.Optional;

@Singleton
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

    @Connectable
    public Optional<UsersRow> register(String name, String email) {
        try {
            return Optional.of(userRepository.createUser(name, email));
        } catch (UniqueViolationException e) {
            return Optional.empty();
        }
    }
}
