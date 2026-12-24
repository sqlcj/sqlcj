package com.example.app.adapter.persistence;

import com.example.app.adapter.persistence.db.repositories.UserRepository;
import com.example.app.application.UserPersistencePort;
import com.example.app.domain.User;

import java.util.Optional;

public class UserPersistenceAdapter implements UserPersistencePort {
    private final UserRepository userRepository;

    public UserPersistenceAdapter(UserRepository userRepository) {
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
