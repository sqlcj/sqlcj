package com.example.app.account.infrastructure;

import com.example.app.account.domain.User;
import com.example.app.account.domain.UserStore;
import com.example.app.account.infrastructure.db.repositories.UserRepository;

import java.util.Optional;

public class JdbcUserStore implements UserStore {
    private final UserRepository userRepository;

    public JdbcUserStore(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    public Optional<User> findByEmail(String email) {
        return userRepository.findUserByEmail(email)
            .map(usersRow -> new User(
                usersRow.id(),
                usersRow.name(),
                usersRow.email()
            ));
    }
}
