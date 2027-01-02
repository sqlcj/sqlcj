---
description: Inject the repositories that sqlcj generates into a Quarkus application, and use them with @Transactional.
---

# Quarkus

After this page, you can inject the generated repositories into your Quarkus
application and use them with `@Transactional`.

First [install sqlcj](../installation.md) for your build, with other
dependencies:

- in place of `sqlcj-runtime`, add `sqlcj-cdi`, which includes it
- in place of the PostgreSQL driver, add the extension `quarkus-jdbc-postgresql`

<!-- example: sqlcj-maven-plugin/src/it/quarkus/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-cdi</artifactId>
    <version>0.3.0</version>
</dependency>
<dependency>
    <groupId>io.quarkus</groupId>
    <artifactId>quarkus-jdbc-postgresql</artifactId>
</dependency>
```

This page was tested with Quarkus 4.0.2 and Java 21 and 25, on the JVM.
`sqlcj-cdi` needs Quarkus 3.7 or later.

## Configure the database

Use the properties of Quarkus. sqlcj has none:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/resources/application.properties -->
```properties
quarkus.datasource.db-kind=postgresql
quarkus.datasource.username=shop
quarkus.datasource.password=secret
quarkus.datasource.jdbc.url=jdbc:postgresql://localhost:5432/shop
```

## Inject a repository

The examples use the tables `users` and `orders` of
[Reading rows](reading-rows.md). In `sqlcj.yaml`, write one
[entry](../reference/configuration.md) for each, `User` and `Order`, with the
same `schema`. The query file of `User` needs the query
[`CreateUser`](inserting-rows.md#insert-a-row-and-get-it-back), and the one of
`Order` needs `CreateOrder`:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/sql/orders.sql -->
```sql
-- name: CreateOrder :exec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);
```

Every generated repository that a bean injects is a bean too. There is nothing to
declare:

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

## Build a native executable

List every repository that a bean injects in one class:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/java/com/example/app/NativeConfiguration.java -->
```java
@RegisterForReflection(targets = {UserRepository.class, OrderRepository.class})
public class NativeConfiguration {
}
```

The build does not report a missing repository. The executable fails when it
first uses that repository.

This was tried once, with Quarkus 4.0.2. It is not part of sqlcj's tests.

## Next steps

- [CDI extension](../reference/runtime.md#cdi-extension) in the reference: your
  own executor, and several databases.
- [Writing many rows](writing-many-rows.md): a batch takes part in the
  transaction too.
- [Testing](testing.md): test your queries against PostgreSQL.
