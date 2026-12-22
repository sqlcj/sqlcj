package com.example.app.db;

import java.time.Duration;
import org.sqlcj.runtime.type.SqlInterval;
import org.sqlcj.runtime.type.ValueConverter;

public final class DurationConverter implements ValueConverter<SqlInterval, Duration> {

    @Override
    public Duration fromDatabase(SqlInterval value) {
        return value.toDuration();
    }

    @Override
    public SqlInterval toDatabase(Duration value) {
        return SqlInterval.of(value);
    }
}
