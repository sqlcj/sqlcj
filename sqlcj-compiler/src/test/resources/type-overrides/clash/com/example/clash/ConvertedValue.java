package com.example.clash;

import org.sqlcj.runtime.type.ValueConverter;

public final class ConvertedValue implements ValueConverter<generated.enums.Mood, com.example.clash.Mood> {

    @Override
    public com.example.clash.Mood fromDatabase(generated.enums.Mood value) {
        return new com.example.clash.Mood(value.value());
    }

    @Override
    public generated.enums.Mood toDatabase(com.example.clash.Mood value) {
        return java.util.Objects.requireNonNull(generated.enums.Mood.fromValue(value.text()));
    }
}
