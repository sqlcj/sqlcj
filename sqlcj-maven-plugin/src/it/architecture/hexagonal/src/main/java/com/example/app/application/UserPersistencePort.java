package com.example.app.application;

import com.example.app.domain.User;

import java.util.Optional;

public interface UserPersistencePort {

    Optional<User> findByEmail(String email);
}
