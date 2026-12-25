package com.example.tracker;

import com.example.tracker.db.repositories.TrackerRepository;
import org.sqlcj.runtime.JdbcTransactions;

import java.util.function.Function;

/** The transactions of plain Java, each over a repository of its own. */
public class JdbcTrackerTransactions implements TrackerTransactions {

    private final JdbcTransactions transactions;

    public JdbcTrackerTransactions(JdbcTransactions transactions) {
        this.transactions = transactions;
    }

    @Override
    public <T> T inTransaction(Function<TrackerRepository, T> work) {
        return transactions.inTransaction(
            transaction -> work.apply(new TrackerRepository(transaction.executor()))
        );
    }
}
