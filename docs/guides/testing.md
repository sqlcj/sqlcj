---
description: Test your SQL queries against PostgreSQL with Testcontainers, and the Java code that calls them without a database.
---

# Testing

After this page, you can test your queries against PostgreSQL, and test the code
that calls them without a database.

## Test against PostgreSQL

sqlcj checks the tables, aliases, and columns in your queries, but it never runs
your SQL. It does
[not check](../reference/supported-sql.md#which-names-sqlcj-checks) function
names, the types in an expression, or the rules of `GROUP BY`. If a test runs
each query once, PostgreSQL rejects these mistakes.

[`verify`](checking-in-ci.md#check-the-queries-against-postgresql) finds them
too. Use both: `verify` covers every query without a test for each, but it runs
none of them, so only a test finds a wrong result.

[Testcontainers](https://testcontainers.com) starts a PostgreSQL in Docker for
the test. Add it to `pom.xml`, next to JUnit and the PostgreSQL driver:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/pom.xml -->
```xml
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>postgresql</artifactId>
    <version>1.21.4</version>
    <scope>test</scope>
</dependency>
```

Start the database once for the test class, and create the repository on it:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/UserRepositoryTest.java -->
```java
@BeforeAll
static void startPostgres() throws Exception {
    postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    postgres.start();
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(postgres.getJdbcUrl());
    dataSource.setUser(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    migrate(dataSource);
    userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
}
```

Create the tables from the same files that sqlcj reads. The test then fails if a
query does not fit them:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/UserRepositoryTest.java -->
```java
private static void migrate(DataSource dataSource) throws Exception {
    try (Stream<Path> files = Files.list(Path.of("sql/migrations"));
        Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
        for (Path file : files.sorted().toList()) {
            statement.execute(Files.readString(file));
        }
    }
}
```

> [!WARNING]
> This applies the files by name, so it puts `V10` before `V2`. If you use
> Flyway, let it do the work: with the location `filesystem:sql/migrations`, it
> applies the directory in the order that sqlcj uses.

Now test the methods as you call them:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/UserRepositoryTest.java -->
```java
@Test
void findsAUserByEmail() {
    UsersRow ada = userRepository.createUser("Ada Lovelace", "ada@example.com");

    assertEquals(
        Optional.of(ada),
        userRepository.findUserByEmail("ada@example.com")
    );
    assertEquals(
        Optional.empty(),
        userRepository.findUserByEmail("nobody@example.com")
    );
}
```

Test the rules of your schema too, such as the unique email:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/UserRepositoryTest.java -->
```java
assertThrows(
    UniqueViolationException.class,
    () -> userRepository.createUser("Grace", "grace@example.com")
);
```

## Test without a database

This class shows the name of a user:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/UserService.java -->
```java
public String displayName(String email) {
    return userRepository.findUserByEmail(email)
        .map(UsersRow::name)
        .orElse("Guest");
}
```

Repositories are `final` classes, so do not replace the repository. Replace the
`QueryExecutor` below it. `FakeExecutor` implements that interface, records each
call, and returns a row that the test gives it:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/FakeExecutor.java -->
```java
@Override
@SuppressWarnings("unchecked")
public <T> Optional<T> queryOptional(
    String repository,
    String query,
    String sql,
    List<? extends @Nullable Object> parameters,
    RowMapper<T> mapper
) {
    calls.add(query + " " + parameters);
    return Optional.of((T) row);
}
```

An `:optional` query calls `queryOptional`. The interface has
[one method for each annotation](../reference/runtime.md#your-own-sql). Let the
methods that the test does not expect throw an exception:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/FakeExecutor.java -->
```java
@Override
public <T> List<T> queryMany(
    String repository,
    String query,
    String sql,
    List<? extends @Nullable Object> parameters,
    RowMapper<T> mapper
) {
    throw new UnsupportedOperationException(query);
}
```

The test creates the real repository on the fake executor:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/UserServiceTest.java -->
```java
UsersRow ada = new UsersRow(
    1L,
    "Ada Lovelace",
    "ada@example.com",
    OffsetDateTime.now(),
    36
);
FakeExecutor executor = new FakeExecutor(ada);
UserService userService = new UserService(new UserRepository(executor));

assertEquals("Ada Lovelace", userService.displayName("ada@example.com"));
assertEquals(List.of("FindUserByEmail [ada@example.com]"), executor.calls);
```

- `36` is the column `age` from [Dynamic queries](dynamic-queries.md). Leave it
  out if your table does not have that column.
- The `mapper` reads a JDBC `ResultSet`. `FakeExecutor` has none, so it ignores
  the mapper.
- The parameters have the order of the `?` in the SQL that runs.
- An enum arrives as `UntypedText[value=paid]`, because PostgreSQL must choose
  its type.

> [!NOTE]
> Such a test does not run your SQL. Keep the test against PostgreSQL for that.

## Next steps

- [Checking in CI](checking-in-ci.md): run sqlcj and your tests for each change.
- [Exceptions](../reference/runtime.md#exceptions): what a call can throw.
