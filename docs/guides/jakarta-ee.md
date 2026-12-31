---
description: Inject the repositories that sqlcj generates into a Jakarta EE application on WildFly, and use them with @Transactional.
---

# Jakarta EE

After this page, you can inject the generated repositories into your Jakarta EE
application and use them with `@Transactional`.

First [install sqlcj](../installation.md) for your build. The server brings the
PostgreSQL driver, so your application does not need it.

This page was tested with WildFly 42.0.1 and Java 21. Other servers were not
tested.

## Configure the database

Create a data source on the server. In WildFly, run these commands in
`jboss-cli.sh -c`:

```text
deploy postgresql-42.7.15.jar --name=postgresql.jar
data-source add --name=ShopDS --jndi-name=java:jboss/datasources/ShopDS --driver-name=postgresql.jar --connection-url=jdbc:postgresql://localhost:5432/shop --user-name=shop --password=secret
```

An XA data source works too.

## Declare the repositories

sqlcj has no starter for Jakarta EE, so declare each repository once.

Create the executor from the `DataSource` of the server, and each repository
from the executor:

```java
@ApplicationScoped
public class SqlcjConfiguration {
    @Resource(lookup = "java:jboss/datasources/ShopDS")
    private DataSource dataSource;

    @Produces
    QueryExecutor queryExecutor() {
        return new JdbcQueryExecutor(dataSource);
    }

    @Produces
    UserRepository userRepository(QueryExecutor queryExecutor) {
        return new UserRepository(queryExecutor);
    }

    @Produces
    OrderRepository orderRepository(QueryExecutor queryExecutor) {
        return new OrderRepository(queryExecutor);
    }
}
```

> [!WARNING]
> Do not make the repositories `@ApplicationScoped`. Generated repositories are
> final classes, and the server cannot create a proxy for them.

## Inject a repository

```java
@ApplicationScoped
public class UserService {
    @Inject
    private UserRepository userRepository;

    @Inject
    private OrderRepository orderRepository;
```

## Use a transaction

Generated methods take part in the transactions of the server:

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

Use `@Transactional` from `jakarta.transaction`. A session bean, such as a
`@Stateless` class, has a transaction without it.

> [!WARNING]
> Do not use `JdbcTransactions` in a transaction of the server. The server does
> not let it commit, so it throws a `TransactionException`.

## Catch an exception

A value that must be unique but already exists gives a
`UniqueViolationException`:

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

Name the same data source in `persistence.xml`:

```xml
<jta-data-source>java:jboss/datasources/ShopDS</jta-data-source>
```

Entities and generated repositories then share a transaction. They are stored
together or not at all.

> [!WARNING]
> JPA can delay writing an entity. Call `EntityManager.flush()` before a generated
> query that must see the change.

## Next steps

- [Writing many rows](writing-many-rows.md): a batch takes part in the
  transaction too.
- [Testing](testing.md): test your queries against PostgreSQL.
