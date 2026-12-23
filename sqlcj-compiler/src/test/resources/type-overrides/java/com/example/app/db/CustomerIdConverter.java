package com.example.app.db;

import com.example.app.CustomerId;
import org.sqlcj.runtime.type.ValueConverter;

public final class CustomerIdConverter implements ValueConverter<Long, CustomerId> {

    @Override
    public CustomerId fromDatabase(Long value) {
        return new CustomerId(value);
    }

    @Override
    public Long toDatabase(CustomerId value) {
        return value.value();
    }
}
