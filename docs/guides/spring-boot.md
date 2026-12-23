# Spring Boot

After this page, you can inject the generated repositories into your Spring Boot
application and use them with `@Transactional`.

The starter needs Spring Boot 4. For Spring Boot 3, or Spring without Boot, see
[Without the starter](#without-the-starter).

## Add the starter

Add the starter and the PostgreSQL driver:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-spring-boot-starter</artifactId>
</dependency>
```

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->
```xml
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

Spring Boot sets the version of the driver. Import the versions of sqlcj under
`<dependencyManagement>` and `<dependencies>`:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-bom</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <type>pom</type>
    <scope>import</scope>
</dependency>
```

The starter includes the sqlcj runtime and `spring-boot-starter-jdbc`. Add the
sqlcj plugin to your build as in the
[quickstart](../quickstart.md#add-sqlcj-to-your-build).

Configure the database with Spring Boot's own properties. sqlcj has none:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/src/main/resources/application.properties -->
```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/shop
spring.datasource.username=shop
spring.datasource.password=secret
```

## Inject a repository

Generate the code below the package of your `@SpringBootApplication` class. For
a class in `com.example.app`, this package works:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/sqlcj.yaml -->
```yaml
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

The starter registers each repository there as a bean, so you inject it like any
other:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/src/main/java/com/example/app/UserService.java -->
```java
@Service
public class UserService {
    private final UserRepository userRepository;
    private final OrderRepository orderRepository;

    public UserService(UserRepository userRepository, OrderRepository orderRepository) {
        this.userRepository = userRepository;
        this.orderRepository = orderRepository;
    }
```

If the starter cannot register a repository that you inject, the application
does not start, and the message says why.
[When the starter does nothing](../reference/runtime.md#when-the-starter-does-nothing)
lists the reasons.

## Use a transaction

Generated methods take part in Spring's transactions:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/src/main/java/com/example/app/UserService.java -->
```java
@Transactional
public UsersRow createUserWithOrder(String name, String email, BigDecimal total) {
    UsersRow user = userRepository.createUser(name, email);
    orderRepository.createOrder(user.id(), total);
    return user;
}
```

If `createOrder` fails, the user is not stored either. Outside a transaction,
each call is stored on its own.

Do not use `JdbcTransactions` in a Spring application. It opens a connection of
its own, so it does not take part in Spring's transaction.

## Catch an exception

If the database reports an error, you get the same exception as from Spring's
`JdbcTemplate`. A value that must be unique but already exists gives a
`DuplicateKeyException`:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/src/main/java/com/example/app/UserService.java -->
```java
public Optional<UsersRow> register(String name, String email) {
    try {
        return Optional.of(userRepository.createUser(name, email));
    } catch (DuplicateKeyException e) {
        return Optional.empty();
    }
}
```

This method is not `@Transactional` on purpose. After an error, PostgreSQL
rejects every later statement of the same transaction. Catch the exception where
the transaction has ended.

[Spring exceptions](../reference/runtime.md#spring-exceptions) lists what each
failure becomes.

## Without the starter

Declare the executor and the repositories yourself:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/src/main/java/com/example/config/SqlcjConfiguration.java -->
```java
@Configuration
@Import({UserRepository.class, OrderRepository.class})
public class SqlcjConfiguration {
    @Bean
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new ExceptionTranslatingQueryExecutor(
            new JdbcQueryExecutor(new TransactionAwareDataSourceProxy(dataSource)),
            new JdbcTemplate(dataSource).getExceptionTranslator());
    }
}
```

- Keep the `TransactionAwareDataSourceProxy`. Without it, a write stays in the
  database when the transaction is rolled back.
- Name each repository in `@Import`, or return it from a `@Bean` method. A
  component scan does not find them.
- `ExceptionTranslatingQueryExecutor` is part of the starter. Use the
  configuration above if you have the starter and
  [turned it off](../reference/runtime.md#when-the-starter-does-nothing).
- In Spring Boot 3 or Spring without Boot, depend on `sqlcj-runtime` and
  Spring's JDBC support instead, and return the `JdbcQueryExecutor` directly.
  You then get the
  [exceptions of the runtime](../reference/runtime.md#exceptions).
- Spring Boot creates the transaction manager. Without Boot, declare a
  `JdbcTransactionManager` on the plain `DataSource` and add
  `@EnableTransactionManagement`.

## Next steps

- [Spring Boot starter](../reference/runtime.md#spring-boot-starter) in the
  reference: its beans, several databases, and JPA.
- [Testing](testing.md): test your queries against PostgreSQL.
