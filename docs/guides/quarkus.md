---
description: Inject the repositories that sqlcj generates into a Quarkus application, and use them with @Transactional.
---

# Quarkus

After this page, you can inject the generated repositories into your Quarkus
application and use them with `@Transactional`.

First [install sqlcj](../installation.md) for your build. In place of the
PostgreSQL driver, add the extension `io.quarkus:quarkus-jdbc-postgresql`.

This page was tested with Quarkus 4.0.2 and Java 21 and 25.

## Configure the database

Use the properties of Quarkus. sqlcj has none:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/resources/application.properties -->
```properties
quarkus.datasource.db-kind=postgresql
quarkus.datasource.username=shop
quarkus.datasource.password=secret
quarkus.datasource.jdbc.url=jdbc:postgresql://localhost:5432/shop
```

## Declare the repositories

sqlcj has no starter for Quarkus, so declare each repository once.

Create the executor from the `DataSource` of Quarkus, and each repository from
the executor:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/java/com/example/app/SqlcjConfiguration.java -->
```java
@Singleton
public class SqlcjConfiguration {
    @Produces
    @Singleton
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new JdbcQueryExecutor(dataSource);
    }

    @Produces
    @Singleton
    UserRepository userRepository(QueryExecutor queryExecutor) {
        return new UserRepository(queryExecutor);
    }

    @Produces
    @Singleton
    OrderRepository orderRepository(QueryExecutor queryExecutor) {
        return new OrderRepository(queryExecutor);
    }
}
```

## Inject a repository

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/java/com/example/app/UserService.java -->
```java
@ApplicationScoped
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

Generated methods take part in the transactions of Quarkus:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/java/com/example/app/UserService.java -->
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

If `createOrder` fails, the user is not stored either. Outside a transaction,
each call is stored on its own.

Use `@Transactional` from `jakarta.transaction`.

> [!WARNING]
> Do not use `JdbcTransactions` in a `@Transactional` method. Quarkus does not
> let it commit, so it throws a `TransactionException`.

## Catch an exception

A value that must be unique but already exists gives a
`UniqueViolationException`:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/java/com/example/app/UserService.java -->
```java
public Optional<UsersRow> register(String name, String email) {
    try {
        return Optional.of(userRepository.createUser(name, email));
    } catch (UniqueViolationException e) {
        return Optional.empty();
    }
}
```

This method is not `@Transactional` on purpose.

> [!WARNING]
> Catch the exception where the transaction has ended. After an error,
> PostgreSQL undoes the whole transaction. If a `@Transactional` method catches
> the error and returns normally, nothing is stored, and you get no exception.

[Exceptions](../reference/runtime.md#exceptions) lists what a call can throw.

## Use it with JPA

With `quarkus-hibernate-orm`, entities and generated repositories share a
transaction. They are stored together or not at all.

> [!WARNING]
> JPA can delay writing an entity. Call `EntityManager.flush()` before a generated
> query that must see the change.

## Next steps

- [Writing many rows](writing-many-rows.md): a batch takes part in the
  transaction too.
- [Testing](testing.md): test your queries against PostgreSQL.
