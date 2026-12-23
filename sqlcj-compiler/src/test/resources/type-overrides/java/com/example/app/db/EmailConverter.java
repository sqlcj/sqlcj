package com.example.app.db;

import com.example.app.Email;
import org.sqlcj.runtime.type.ValueConverter;

public final class EmailConverter implements ValueConverter<String, Email> {

    @Override
    public Email fromDatabase(String value) {
        return new Email(value);
    }

    @Override
    public String toDatabase(Email value) {
        return value.value();
    }
}
