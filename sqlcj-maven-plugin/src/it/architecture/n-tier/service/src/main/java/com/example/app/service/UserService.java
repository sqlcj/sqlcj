package com.example.app.service;

import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;

import java.util.List;

public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public List<String> listNames() {
        return userRepository.listUsers()
            .stream()
            .map(UsersRow::name)
            .toList();
    }
}
