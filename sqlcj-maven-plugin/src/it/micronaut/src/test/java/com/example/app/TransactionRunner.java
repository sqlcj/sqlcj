package com.example.app;

import io.micronaut.data.connection.annotation.Connectable;
import jakarta.inject.Singleton;
import jakarta.transaction.Transactional;

import java.util.function.Supplier;

/** Runs the same work with a transaction and without one. */
@Singleton
public class TransactionRunner {

    /** What the work throws to make its method fail. */
    static final class Failure extends RuntimeException {
    }

    @Transactional
    public <T> T inTransaction(Supplier<T> work) {
        return work.get();
    }

    @Connectable
    public <T> T withoutTransaction(Supplier<T> work) {
        return work.get();
    }
}
