package com.example.app;

import org.sqlcj.runtime.type.ValueConverter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
