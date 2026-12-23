package com.example.user;

import com.example.user.db.repositories.UserRepository;

public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public boolean userExists(long userId) {
        return userRepository.findUserById(userId).isPresent();
    }
}
