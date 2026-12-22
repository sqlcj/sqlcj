package com.example.clash;

import org.sqlcj.runtime.type.ValueConverter;

public final class JsonConverter implements ValueConverter<java.lang.String, com.example.clash.other.List> {

    @Override
    public com.example.clash.other.List fromDatabase(java.lang.String value) {
        return new com.example.clash.other.List(value);
    }

    @Override
    public java.lang.String toDatabase(com.example.clash.other.List value) {
        return value.text();
    }
}
