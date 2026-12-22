package com.example.app.db;

import com.example.app.Feeling;
import generated.enums.Mood;
import org.sqlcj.runtime.type.ValueConverter;

public final class FeelingConverter implements ValueConverter<Mood, Feeling> {

    @Override
    public Feeling fromDatabase(Mood value) {
        return value == Mood.HAPPY ? Feeling.GOOD : Feeling.BAD;
    }

    @Override
    public Mood toDatabase(Feeling value) {
        return value == Feeling.GOOD ? Mood.HAPPY : Mood.SAD;
    }
}
