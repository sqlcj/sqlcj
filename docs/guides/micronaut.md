---
description: Inject the repositories that sqlcj generates into a Micronaut application, and use them with @Transactional.
---

# Micronaut

After this page, you can inject the generated repositories into your Micronaut
application and use them with `@Transactional`.

First [install sqlcj](../installation.md) for your build.

This page was tested with Micronaut 5.2.11, Java 25, and Maven.

## Add the transaction support

1. Add the connection pool and the transactions to your dependencies:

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

2. Add the annotation processor to the `maven-compiler-plugin`. The version comes
    from the parent `micronaut-parent`:

    <!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->

    ```xml
    <annotationProcessorPaths combine.children="append">
        <path>
            <groupId>io.micronaut.data</groupId>
            <artifactId>micronaut-data-processor</artifactId>
            <version>${micronaut.data.version}</version>
        </path>
    </annotationProcessorPaths>
    ```

> [!WARNING]
> If both are missing, Micronaut ignores `@Transactional` and reports nothing.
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

## Declare the repositories

sqlcj has no starter for Micronaut, so declare each repository once.

Create the executor from the `DataSource` of Micronaut, and each repository from
the executor:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/src/main/java/com/example/app/SqlcjFactory.java -->
```java
@Factory
public class SqlcjFactory {
    @Singleton
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new JdbcQueryExecutor(dataSource);
    }

    @Singleton
    UserRepository userRepository(QueryExecutor queryExecutor) {
        return new UserRepository(queryExecutor);
    }

    @Singleton
    OrderRepository orderRepository(QueryExecutor queryExecutor) {
        return new OrderRepository(queryExecutor);
    }
}
```

## Inject a repository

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

- [Writing many rows](writing-many-rows.md): a batch takes part in the
  transaction too.
- [Testing](testing.md): test your queries against PostgreSQL.
