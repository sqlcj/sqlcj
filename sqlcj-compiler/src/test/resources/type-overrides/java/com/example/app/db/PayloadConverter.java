package com.example.app.db;

import com.example.app.Payload;
import org.sqlcj.runtime.type.ValueConverter;

public final class PayloadConverter implements ValueConverter<byte[], Payload> {

    @Override
    public Payload fromDatabase(byte[] value) {
        return new Payload(value.length, value[0]);
    }

    @Override
    public byte[] toDatabase(Payload value) {
        return new byte[] {value.first()};
    }
}
