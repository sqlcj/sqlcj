package com.example.app.db;

import com.example.app.Title;
import org.sqlcj.runtime.type.ValueConverter;

public final class TitleConverter implements ValueConverter<String, Title> {

    @Override
    public Title fromDatabase(String value) {
        return new Title(value);
    }

    @Override
    public String toDatabase(Title value) {
        return value.value();
    }
}
