package com.example.app.application;

import com.example.app.domain.User;

public class UserService {

    private final UserPersistencePort userPersistencePort;

    public UserService(UserPersistencePort userPersistencePort) {
        this.userPersistencePort = userPersistencePort;
    }

    public User getByEmail(String email) {
        return userPersistencePort.findByEmail(email)
            .orElseThrow(() -> new IllegalArgumentException(
                "No user has the email " + email
            ));
    }
}
