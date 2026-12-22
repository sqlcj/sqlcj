package com.example.clash.other;

import org.sqlcj.runtime.type.ValueConverter;

public final class Converter implements ValueConverter<java.lang.String, com.example.clash.String> {

    @Override
    public com.example.clash.String fromDatabase(java.lang.String value) {
        return new com.example.clash.String(value);
    }

    @Override
    public java.lang.String toDatabase(com.example.clash.String value) {
        return value.text();
    }
}
