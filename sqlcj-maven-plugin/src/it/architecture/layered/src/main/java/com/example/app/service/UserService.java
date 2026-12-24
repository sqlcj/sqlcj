package com.example.app.service;

import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;

public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public UsersRow getByEmail(String email) {
        return userRepository.findUserByEmail(email)
            .orElseThrow(() -> new IllegalArgumentException(
                "No user has the email " + email
            ));
    }
}
