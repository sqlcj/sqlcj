package org.sqlcj.spring.boot.autoconfigure.repositories.archive;

import org.sqlcj.runtime.QueryExecutor;

/**
 * A marked repository of another generated package, equally named as the one of
 * the package above it, so the starter must register both.
 */
@org.sqlcj.runtime.GeneratedRepository
public final class NotesRepository {

    private final QueryExecutor executor;

    public NotesRepository(QueryExecutor executor) {
        this.executor = executor;
    }

    public QueryExecutor executor() {
        return executor;
    }
}
