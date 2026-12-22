package com.example.clash;

import org.sqlcj.runtime.type.ValueConverter;

public final class JSONConverter implements ValueConverter<java.lang.String, com.example.clash.Builder> {

    @Override
    public com.example.clash.Builder fromDatabase(java.lang.String value) {
        return new com.example.clash.Builder(value);
    }

    @Override
    public java.lang.String toDatabase(com.example.clash.Builder value) {
        return value.text();
    }
}
