package com.example.app;

import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;

public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public String displayName(String email) {
        return userRepository.findUserByEmail(email)
            .map(UsersRow::name)
            .orElse("Guest");
    }
}
