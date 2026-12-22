package com.example.app.db;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.sqlcj.runtime.type.ValueConverter;

public final class InstantConverter implements ValueConverter<OffsetDateTime, Instant> {

    @Override
    public Instant fromDatabase(OffsetDateTime value) {
        return value.toInstant();
    }

    @Override
    public OffsetDateTime toDatabase(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }
}
