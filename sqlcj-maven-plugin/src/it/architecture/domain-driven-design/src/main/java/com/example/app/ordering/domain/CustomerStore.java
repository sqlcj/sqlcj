package com.example.app.ordering.domain;

import java.util.Optional;

public interface CustomerStore {

    Optional<Customer> findById(long id);
}
