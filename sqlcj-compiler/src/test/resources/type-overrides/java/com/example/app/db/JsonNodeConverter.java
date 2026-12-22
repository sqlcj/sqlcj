package com.example.app.db;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.sqlcj.runtime.type.ValueConverter;

public final class JsonNodeConverter implements ValueConverter<String, JsonNode> {

    @Override
    public JsonNode fromDatabase(String value) {
        return JsonMapper.shared().readTree(value);
    }

    @Override
    public String toDatabase(JsonNode value) {
        return value.toString();
    }
}
