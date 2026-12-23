package com.example.app;

import org.sqlcj.runtime.type.ValueConverter;

public final class AuthorIdConverter implements ValueConverter<Long, AuthorId> {

    @Override
    public AuthorId fromDatabase(Long value) {
        return new AuthorId(value);
    }

    @Override
    public Long toDatabase(AuthorId value) {
        return value.value();
    }
}
