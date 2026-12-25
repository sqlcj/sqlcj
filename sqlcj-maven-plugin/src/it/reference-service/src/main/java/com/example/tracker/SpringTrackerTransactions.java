package com.example.tracker;

import com.example.tracker.db.repositories.TrackerRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Function;

/** Spring's transactions, all over the one repository the starter registers. */
@Component
public class SpringTrackerTransactions implements TrackerTransactions {

    private final TrackerRepository trackerRepository;

    public SpringTrackerTransactions(TrackerRepository trackerRepository) {
        this.trackerRepository = trackerRepository;
    }

    @Override
    @Transactional
    public <T> T inTransaction(Function<TrackerRepository, T> work) {
        return work.apply(trackerRepository);
    }
}
