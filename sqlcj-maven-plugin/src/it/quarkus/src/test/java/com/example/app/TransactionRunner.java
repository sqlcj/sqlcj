package com.example.app;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import java.util.function.Supplier;

/** Runs the same work with a transaction and without one. */
@ApplicationScoped
public class TransactionRunner {

    /** What the work throws to make its method fail. */
    static final class Failure extends RuntimeException {
    }

    @Transactional
    public <T> T inTransaction(Supplier<T> work) {
        return work.get();
    }

    public <T> T withoutTransaction(Supplier<T> work) {
        return work.get();
    }
}
