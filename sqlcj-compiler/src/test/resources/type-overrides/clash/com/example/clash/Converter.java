package com.example.clash;

import org.sqlcj.runtime.type.ValueConverter;

public final class Converter implements ValueConverter<java.util.UUID, com.example.clash.List> {

    @Override
    public com.example.clash.List fromDatabase(java.util.UUID value) {
        return new com.example.clash.List(value.toString());
    }

    @Override
    public java.util.UUID toDatabase(com.example.clash.List value) {
        return java.util.UUID.fromString(value.text());
    }
}
