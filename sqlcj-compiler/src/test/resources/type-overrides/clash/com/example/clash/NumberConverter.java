package com.example.clash;

import org.sqlcj.runtime.type.ValueConverter;

public final class NumberConverter implements ValueConverter<java.lang.Long, com.example.clash.SensorsRow> {

    @Override
    public com.example.clash.SensorsRow fromDatabase(java.lang.Long value) {
        return new com.example.clash.SensorsRow(value.toString());
    }

    @Override
    public java.lang.Long toDatabase(com.example.clash.SensorsRow value) {
        return java.lang.Long.valueOf(value.text());
    }
}
