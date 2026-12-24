package com.example.app;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.RowMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Records each call and returns one row, without a database. */
class FakeExecutor implements QueryExecutor {
    final List<String> calls = new ArrayList<>();
    private final Object row;

    FakeExecutor(Object row) {
        this.row = row;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Optional<T> queryOptional(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        calls.add(query + " " + parameters);
        return Optional.of((T) row);
    }

    @Override
    public int execute(String repository, String query, String sql,
        List<? extends @Nullable Object> parameters) {
        calls.add(query + " " + parameters);
        return 1;
    }

    @Override
    public <T> T queryOne(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        throw new UnsupportedOperationException(query);
    }

    @Override
    public <T> List<T> queryMany(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        throw new UnsupportedOperationException(query);
    }

    @Override
    public int[] executeBatch(String repository, String query, String sql,
        List<? extends List<? extends @Nullable Object>> batch) {
        throw new UnsupportedOperationException(query);
    }
}
