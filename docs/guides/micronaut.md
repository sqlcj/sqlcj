---
description: Inject the repositories that sqlcj generates into a Micronaut application, and use them with @Transactional.
---

# Micronaut

After this page, you can inject the generated repositories into your Micronaut
application and use them with `@Transactional`.

First [install sqlcj](../installation.md) for your build. In place of
`sqlcj-runtime`, add `sqlcj-micronaut`, which includes it.

This page was tested with Micronaut 5.2.11 and Java 25, with Maven and with
Gradle 9.6.1. `sqlcj-micronaut` needs Micronaut 4.0 or later. Micronaut 4 needs
Java 17 or later, and Micronaut 5 needs Java 25 or later.

## Add the dependencies

### With Maven

1. Add sqlcj to your dependencies:

    <!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->

    ```xml
    <dependency>
        <groupId>org.sqlcj</groupId>
        <artifactId>sqlcj-micronaut</artifactId>
        <version>0.3.0</version>
    </dependency>
    ```

2. Add the connection pool and the transactions:

    <!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->

    ```xml
    <dependency>
        <groupId>io.micronaut.sql</groupId>
        <artifactId>micronaut-jdbc-hikari</artifactId>
    </dependency>
    <dependency>
        <groupId>io.micronaut.data</groupId>
        <artifactId>micronaut-data-tx-jdbc</artifactId>
    </dependency>
    ```

3. Add both annotation processors to the `maven-compiler-plugin`. The version of
    the second one comes from the parent `micronaut-parent`:

    <!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->

    ```xml
    <annotationProcessorPaths combine.children="append">
        <path>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-micronaut</artifactId>
            <version>0.3.0</version>
        </path>
        <path>
            <groupId>io.micronaut.data</groupId>
            <artifactId>micronaut-data-processor</artifactId>
            <version>${micronaut.data.version}</version>
        </path>
    </annotationProcessorPaths>
    ```

### With Gradle

Use the plugin `io.micronaut.application`, and add these dependencies:

- `org.sqlcj:sqlcj-micronaut` as `implementation` and as `annotationProcessor`,
  both in the version of the sqlcj plugin
- `io.micronaut.sql:micronaut-jdbc-hikari` and
  `io.micronaut.data:micronaut-data-tx-jdbc` as `implementation`
- `org.postgresql:postgresql` as `runtimeOnly`

The plugin of Micronaut adds `micronaut-data-processor` itself.

### If a processor is missing

Without `sqlcj-micronaut` as an annotation processor, no repository is a bean. A
web application still starts, but the first request that needs a repository fails
with `No bean of type`.

If a `@Transactional` method fails with `No current connection present`,
`micronaut-data-processor` is missing.

> [!WARNING]
> If `micronaut-data-tx-jdbc` and `micronaut-data-processor` are missing,
> Micronaut ignores `@Transactional` and reports nothing.
> What a method wrote before it failed then stays in the database.

## Configure the database

Use the properties of Micronaut. sqlcj has none:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/src/main/resources/application.properties -->
```properties
datasources.default.url=jdbc:postgresql://localhost:5432/shop
datasources.default.username=shop
datasources.default.password=secret
datasources.default.driver-class-name=org.postgresql.Driver
```

## Inject a repository

The examples use the tables `users` and `orders` of
[Reading rows](reading-rows.md). In `sqlcj.yaml`, write one
[entry](../reference/configuration.md) for each, `User` and `Order`, with the
same `schema`. The query file of `User` needs the query
[`CreateUser`](inserting-rows.md#insert-a-row-and-get-it-back), and the one of
`Order` needs `CreateOrder`:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/sql/orders.sql -->
```sql
-- name: CreateOrder :exec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);
```

Every generated repository is a bean. There is nothing to declare:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/src/main/java/com/example/app/UserService.java -->
```java
@Singleton
public class UserService {
    private final UserRepository userRepository;
    private final OrderRepository orderRepository;

    public UserService(
        UserRepository userRepository,
        OrderRepository orderRepository
    ) {
        this.userRepository = userRepository;
        this.orderRepository = orderRepository;
    }
```

## Use a transaction

Generated methods take part in the transactions of Micronaut:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/src/main/java/com/example/app/UserService.java -->
```java
@Transactional
public UsersRow createUserWithOrder(
    String name,
    String email,
    BigDecimal total
) {
    UsersRow user = userRepository.createUser(name, email);
    orderRepository.createOrder(user.id(), total);
    return user;
}
```

If `createOrder` fails, the user is not stored either.

Use `@Transactional` from `jakarta.transaction`.

> [!WARNING]
> Do not use `JdbcTransactions` in a Micronaut application. In a
> `@Transactional` method, it commits what the method wrote before, and a later
> failure does not undo it.

## Call it without a transaction

Micronaut gives out a connection only in a method that is `@Transactional` or
`@Connectable`. In any other method, a call fails with a
`NoConnectionException`.

In a `@Connectable` method, each call is stored on its own. This method uses it
to catch an exception:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/src/main/java/com/example/app/UserService.java -->
```java
@Connectable
public Optional<UsersRow> register(String name, String email) {
    try {
        return Optional.of(userRepository.createUser(name, email));
    } catch (UniqueViolationException e) {
        return Optional.empty();
    }
}
```

A value that must be unique but already exists gives a
`UniqueViolationException`. The method is not `@Transactional` on purpose.

> [!WARNING]
> Catch the exception where the transaction has ended. After an error,
> PostgreSQL undoes the whole transaction. If a `@Transactional` method catches
> the error and returns normally, nothing is stored, and you get no exception.

[Exceptions](../reference/runtime.md#exceptions) lists what a call can throw.

## Use it with JPA

With `micronaut-hibernate-jpa`, add `micronaut-data-tx-hibernate` in place of
`micronaut-data-tx-jdbc`. Entities and generated repositories then share a
transaction. They are stored together or not at all.

> [!WARNING]
> JPA can delay writing an entity. Call `EntityManager.flush()` before a generated
> query that must see the change.

## Next steps

- [Micronaut module](../reference/runtime.md#micronaut-module) in the reference:
  your own executor, and several databases.
- [Writing many rows](writing-many-rows.md): a batch takes part in the
  transaction too.
- [Testing](testing.md): test your queries against PostgreSQL.
