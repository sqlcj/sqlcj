package com.example.app.db;

import com.example.app.UserId;
import java.util.UUID;
import org.sqlcj.runtime.type.ValueConverter;

public final class UserIdConverter implements ValueConverter<UUID, UserId> {

    @Override
    public UserId fromDatabase(UUID value) {
        return new UserId(value);
    }

    @Override
    public UUID toDatabase(UserId value) {
        return value.value();
    }
}
