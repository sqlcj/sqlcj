package com.example.tracker;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.RowMapper;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Adds the name of each query to a set once the delegate has returned, so a
 * query that failed is not recorded.
 */
class RecordingQueryExecutor implements QueryExecutor {

    private final QueryExecutor delegate;
    private final Set<String> returned;

    RecordingQueryExecutor(QueryExecutor delegate, Set<String> returned) {
        this.delegate = delegate;
        this.returned = returned;
    }

    @Override
    public <T> T queryOne(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        return record(query, delegate.queryOne(repository, query, sql, parameters, mapper));
    }

    @Override
    public <T> Optional<T> queryOptional(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        return record(query, delegate.queryOptional(repository, query, sql, parameters, mapper));
    }

    @Override
    public <T> List<T> queryMany(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        return record(query, delegate.queryMany(repository, query, sql, parameters, mapper));
    }

    @Override
    public int execute(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters
    ) {
        return record(query, delegate.execute(repository, query, sql, parameters));
    }

    @Override
    public int[] executeBatch(
        String repository,
        String query,
        String sql,
        List<? extends List<? extends @Nullable Object>> batch
    ) {
        return record(query, delegate.executeBatch(repository, query, sql, batch));
    }

    /** The result is an argument, so the delegate has returned before this runs. */
    private <R> R record(String query, R result) {
        returned.add(query);

        return result;
    }
}
