---
description: Use your own Java types in the generated code, such as a UserId instead of a Long for a PostgreSQL column.
---

# Type overrides

After this page, the generated code uses your own Java types, such as a `UserId`
instead of a `Long`.

With a `UserId`, the compiler finds a call that passes the ID of an order where
the ID of a user belongs.

## Write the type and its converter

Write both classes in `src/main/java`, like the rest of your code:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/UserId.java -->
```java
package com.example.app;

public record UserId(long value) {
}
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/UserIdConverter.java -->
```java
public final class UserIdConverter implements ValueConverter<Long, UserId> {
    @Override
    public UserId fromDatabase(Long value) {
        return new UserId(value);
    }

    @Override
    public Long toDatabase(UserId value) {
        return value.value();
    }
}
```

`Long` is the type that sqlcj uses for a `BIGINT`. The
[type table](../reference/postgresql-types.md#type-table) has the others. The
converter never gets `null`.

## Use it for a column

Name the columns in `sqlcj.yaml`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sqlcj-overrides.yaml -->
```yaml
java:
  package: com.example.app.account.db
  out: target/generated-sources/sqlcj
  overrides:
    - column: [users.id, orders.user_id]
      javaType: com.example.app.UserId
      converter: com.example.app.UserIdConverter
```

The generated code now takes and returns a `UserId`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/TypeOverrideTest.java -->
```java
UsersRow user = userRepository.getUser(new UserId(1));
UserId id = user.id();
```

> [!NOTE]
> List the foreign keys too, as `orders.user_id` here. sqlcj does not follow a
> `REFERENCES`.

## Use it for a type

With `type` instead of `column`, an override applies to all columns of a
PostgreSQL type. An override of the column or of its domain wins over it. This
one reads `JSONB` with Jackson 3, so add `tools.jackson.core:jackson-databind` to
your dependencies:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sqlcj-overrides.yaml -->
```yaml
- type: jsonb
  javaType: tools.jackson.databind.JsonNode
  converter: com.example.app.JsonNodeConverter
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/JsonNodeConverter.java -->
```java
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
```

The type can also be an enum type or a domain from your schema.

## If the build fails

sqlcj reports an unknown type or column. It runs before your classes are
compiled, so the Java compiler reports a missing class or a converter with the
wrong types, in the generated file.

## Next steps

- [Type overrides](../reference/postgresql-types.md#type-overrides) in the
  reference: where an override applies, and which one wins.
- [Override fields](../reference/configuration.md#override-fields): the fields
  in `sqlcj.yaml`, also for one entry alone.
