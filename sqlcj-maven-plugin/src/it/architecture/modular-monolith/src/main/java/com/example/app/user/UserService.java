package com.example.app.user;

import com.example.app.user.db.repositories.UserRepository;
import com.example.app.user.db.rows.UsersRow;

public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public long getIdByEmail(String email) {
        return userRepository.findUserByEmail(email)
            .map(UsersRow::id)
            .orElseThrow(() -> new IllegalArgumentException(
                "No user has the email " + email
            ));
    }
}
