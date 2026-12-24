package com.example.app.account.domain;

import java.util.Optional;

public interface UserStore {

    Optional<User> findByEmail(String email);
}
