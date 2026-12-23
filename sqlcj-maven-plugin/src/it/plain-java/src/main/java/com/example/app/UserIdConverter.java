package com.example.app;

import org.sqlcj.runtime.type.ValueConverter;

public final class UserIdConverter implements ValueConverter<Long, UserId> {
    @Override
    public UserId fromDatabase(Long value) {
        return new UserId(value);
    }

    @Override
    public Long toDatabase(UserId value) {
        return value.value();
    }
}
