package com.example.tracker;

import com.example.tracker.db.repositories.TrackerRepository;

import java.util.function.Function;

/** Runs a unit of work on the generated repository in one transaction. */
public interface TrackerTransactions {

    /**
     * Commits when {@code work} returns, and rolls back and rethrows the same
     * exception when it throws an unchecked one.
     */
    <T> T inTransaction(Function<TrackerRepository, T> work);
}
