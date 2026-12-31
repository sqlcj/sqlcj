package org.sqlcj.cdi.repositories;

import org.sqlcj.runtime.GeneratedRepository;
import org.sqlcj.runtime.QueryExecutor;

/**
 * Stands for a repository sqlcj generated. Unlike generated code it exposes its
 * executor, so a test can tell which one it was built from.
 */
@GeneratedRepository
public final class OrdersRepository {

    private final QueryExecutor executor;

    public OrdersRepository(QueryExecutor executor) {
        this.executor = executor;
    }

    public QueryExecutor executor() {
        return executor;
    }
}
