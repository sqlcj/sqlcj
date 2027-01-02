---
description: Inject the repositories that sqlcj generates into a Jakarta EE application on WildFly or Open Liberty, and use them with @Transactional.
---

# Jakarta EE

After this page, you can inject the generated repositories into your Jakarta EE
application and use them with `@Transactional`.

First [install sqlcj](../installation.md) for your build. In place of
`sqlcj-runtime`, add `sqlcj-cdi`, which includes it. The server brings the
PostgreSQL driver, so your application does not need it.

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-cdi</artifactId>
    <version>0.3.0</version>
</dependency>
```

This page was tested with WildFly 42.0.1 on Java 21 and with Open Liberty
26.0.0.9 on Java 17. `sqlcj-cdi` supports Jakarta EE 10, which has
CDI 4.0, on these two servers.

## Configure the database

Create a data source on the server. In WildFly, run these commands in
`jboss-cli.sh -c`:

```text
deploy postgresql-42.7.15.jar --name=postgresql.jar
data-source add --name=ShopDS --jndi-name=java:jboss/datasources/ShopDS --driver-name=postgresql.jar --connection-url=jdbc:postgresql://localhost:5432/shop --user-name=shop --password=secret --validate-on-match=true --valid-connection-checker-class-name=org.jboss.jca.adapters.jdbc.extensions.postgres.PostgreSQLValidConnectionChecker
```

With the last two options, WildFly checks each connection before your
application gets it, so the application works again after the database restarts.

An XA data source works too.

In Open Liberty, put the driver beside `server.xml` as `postgresql.jar`, and add
this to `server.xml`. `serverName` is the host of your database:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/servers/open-liberty.xml -->
```xml
<library id="postgresql">
    <file name="${server.config.dir}/postgresql.jar"/>
</library>
<dataSource id="DefaultDataSource">
    <jdbcDriver libraryRef="postgresql"/>
    <properties.postgresql serverName="postgres" portNumber="5432" databaseName="shop" user="shop" password="secret"/>
</dataSource>
```

## Declare the data source

Declare the data source of the server as a bean, once:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/src/main/java/com/example/app/Database.java -->
```java
@ApplicationScoped
public class Database {
    @Produces
    @Resource(lookup = "java:comp/DefaultDataSource")
    private DataSource dataSource;
}
```

`java:comp/DefaultDataSource` is the default data source of the server. In Open
Liberty, it is the one above. In WildFly, write the name from your command in its
place, `java:jboss/datasources/ShopDS`.

## Inject a repository

The examples use the tables `users` and `orders` of
[Reading rows](reading-rows.md). In `sqlcj.yaml`, write one
[entry](../reference/configuration.md) for each, `User` and `Order`, with the
same `schema`. The query file of `User` needs the query
[`CreateUser`](inserting-rows.md#insert-a-row-and-get-it-back), and the one of
`Order` needs `CreateOrder`:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/sql/orders.sql -->
```sql
-- name: CreateOrder :exec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);
```

Every generated repository that a bean injects is a bean too. There is nothing
else to declare:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/src/main/java/com/example/app/UserService.java -->
```java
@ApplicationScoped
public class UserService {
    @Inject
    private UserRepository userRepository;

    @Inject
    private OrderRepository orderRepository;
```

> [!WARNING]
> Inject a repository into a CDI bean, a REST resource, or a session bean. In Open
> Liberty, an application in which only a servlet injects a repository does not
> start. Inject your service there instead.

## Use a transaction

Generated methods take part in the transactions of the server:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/src/main/java/com/example/app/UserService.java -->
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

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/src/main/java/com/example/app/UserService.java -->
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

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/src/main/resources/META-INF/persistence.xml -->
```xml
<jta-data-source>java:comp/DefaultDataSource</jta-data-source>
```

In WildFly, write the name from your command here too,
`java:jboss/datasources/ShopDS`.

Entities and generated repositories then share a transaction. They are stored
together or not at all.

> [!WARNING]
> JPA can delay writing an entity. Call `EntityManager.flush()` before a generated
> query that must see the change.

## Next steps

- [CDI extension](../reference/runtime.md#cdi-extension) in the reference: your
  own executor, and several databases.
- [Writing many rows](writing-many-rows.md): a batch takes part in the
  transaction too.
- [Testing](testing.md): test your queries against PostgreSQL.
