package com.example.app;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection(targets = {UserRepository.class, OrderRepository.class})
public class NativeConfiguration {
}
