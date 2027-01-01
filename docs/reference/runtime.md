---
description: Look up the Java classes that sqlcj code runs on, with executors, transactions, exceptions, the Spring Boot starter, the CDI extension, and the Micronaut module.
---

# Runtime

Use this page to look up the classes that the generated code runs on: executors,
transactions, and exceptions. They are in `sqlcj-runtime`, in the package
`org.sqlcj.runtime`. The last three sections are about the
[CDI extension](#cdi-extension), the [Micronaut module](#micronaut-module), and
the [Spring Boot starter](#spring-boot-starter).

## Executors

A repository runs its queries through a `QueryExecutor`. `JdbcQueryExecutor` is
the one for JDBC:

```java
UserRepository userRepository =
    new UserRepository(new JdbcQueryExecutor(dataSource));
```

| Constructor | Connection |
| --- | --- |
| `new JdbcQueryExecutor(dataSource)` | Takes a connection for each call and closes it after the call |
| `new JdbcQueryExecutor(connection)` | Uses your connection. It never commits, rolls back, or closes it. |

Both also take a `ConstraintNameReader` as the second argument; see
[Constraint names](#constraint-names).

- With a `DataSource`, one executor and its repositories can be used from all
  threads, if the `DataSource` can.
- With a `Connection`, use them from one thread at a time.
- Calls block until the database answers.

## Transactions

`JdbcTransactions` runs several calls in one transaction:

```java
JdbcTransactions transactions = new JdbcTransactions(dataSource);

UsersRow user = transactions.inTransaction(transaction -> {
    UserRepository userRepository = new UserRepository(transaction.executor());
    UsersRow created = userRepository.createUser(
        "Ada Lovelace",
        "ada@example.com"
    );
    userRepository.createOrder(created.id(), new BigDecimal("9.99"));
    return created;
});
```

- If the callback returns, the transaction is committed. `inTransaction` returns
  the callback's value. `useTransaction` is for a callback without a value.
- The callback is a `TransactionCallback`, or a `TransactionConsumer` for
  `useTransaction`. It gets a `JdbcTransaction`.
- If the callback throws, the transaction is rolled back, and you get the same
  exception.
- Create the repositories in the callback, from `transaction.executor()`. A
  repository from outside does not take part in the transaction.
- For plain JDBC, use `transaction.connection()`. Do not commit, roll back, or
  close it, and do not use it after the callback.
- A transaction inside another one is independent and has its own connection.
- If the commit fails, sqlcj rolls back. After each transaction, it turns
  auto-commit on again, but only if it was on before.
- If a rollback or turning on auto-commit fails, sqlcj ends the connection, so
  that a pool cannot use it again. You get that failure as a suppressed
  exception, or as a `TransactionException` if nothing else failed.
- For a savepoint, manage a connection yourself and use
  `new JdbcQueryExecutor(connection)`.

### Transaction options

Each of these methods returns a new `JdbcTransactions` with the option. The new
one keeps the other options and your executor function, and the old one does not
change.

| Method | Transactions of the result |
| --- | --- |
| `withIsolation(IsolationLevel)` | Run at `READ_COMMITTED`, `REPEATABLE_READ`, or `SERIALIZABLE` |
| `readOnly()` | Cannot write. A write gives a `QueryExecutionException` with the SQLSTATE `25006`. |

- Without an option, a transaction uses the settings of its connection.
- sqlcj sets the options with `SET TRANSACTION`, before your callback runs. They
  end with the transaction, so they never stay on a pooled connection. If they
  cannot be set, you get a `TransactionException`, and the callback does not run.
- A conflict is a `TransactionConflictException`, from a statement or from the
  commit. sqlcj does not run the transaction again;
  [your code can](../guides/transactions.md#run-it-again-after-a-conflict).

In a Spring application, use `@Transactional` instead; see
[Spring Boot](../guides/spring-boot.md#use-a-transaction).

## Your own SQL

For a query that sqlcj does not support, call the executor yourself:

```java
int deleted = executor.execute(
    "UserService", "DeleteOldUsers",
    "DELETE FROM users WHERE created_at < ?",
    List.of(limit));
```

The first two arguments are names of your choice. They appear in the messages of
exceptions. The SQL has a `?` for each parameter, and the list has the values in
the same order. For a `null` value, use `Arrays.asList`.

A query also needs a `RowMapper`, a function that reads one row:

```java
long total = executor.queryOne(
    "UserService", "CountUsers",
    "SELECT count(*) FROM users",
    List.of(),
    resultSet -> resultSet.getLong(1));
```

| Method | Returns | Used for |
| --- | --- | --- |
| `queryOne` | One result | `:one` |
| `queryOptional` | An `Optional` | `:optional` |
| `queryMany` | A `List` | `:many` |
| `execute` | The number of affected rows | `:exec` |
| `executeBatch` | A number for each element | `:batchexec` |

- Inside a transaction, use `transaction.executor()`. Your SQL and the generated
  methods then share the transaction.
- Each value is passed to JDBC's `setObject`. For an array, pass
  `new SqlArray("int8", ids)`, with PostgreSQL's name of the element type. For a
  type such as an enum or `JSONB`, pass `new UntypedText(...)`, or cast in the
  SQL, as in `?::jsonb`. Both classes are in `org.sqlcj.runtime.type`.

## Decorating an executor

All generated methods go through `QueryExecutor`. To log or measure them, write
a class that implements it and calls another executor. One of its five methods
looks like this:

```java
@Override
public <T> T queryOne(
    String repository,
    String query,
    String sql,
    List<? extends @Nullable Object> parameters,
    RowMapper<T> mapper
) {
    long started = System.nanoTime();
    try {
        return delegate.queryOne(repository, query, sql, parameters, mapper);
    } finally {
        record(repository, query, System.nanoTime() - started);
    }
}
```

Use the class for transactions too:

```java
JdbcTransactions transactions = new JdbcTransactions(
    dataSource,
    connection -> new TimedQueryExecutor(new JdbcQueryExecutor(connection))
);
```

## Exceptions

If a call fails, it throws a `QueryExecutionException` or one of its subclasses.
They are in `org.sqlcj.runtime.exception` and are unchecked. The message names
the query and the repository:

```text
Failed to execute query 'CreateUser' in UserRepository
```

The message does not name the package. If two packages have a `UserRepository`,
their messages look the same, and the stack trace shows which one it was.

| Exception | Reason | SQLSTATE |
| --- | --- | --- |
| `QueryCardinalityException` | `:one` found no row or more than one, or `:optional` found more than one | none |
| `ConstraintViolationException` | A constraint failed. The next four are its subclasses. | other codes of class `23` |
| `UniqueViolationException` | A value already exists in a unique column or a primary key | `23505` |
| `ForeignKeyViolationException` | A foreign key failed | `23503` |
| `NotNullViolationException` | `NULL` was written to a `NOT NULL` column | `23502` |
| `CheckViolationException` | A `CHECK` failed | `23514` |
| `TransactionConflictException` | A serialization failure or a deadlock. Run the transaction again. | `40001`, `40P01` |
| `QueryTimeoutException` | The query was cancelled, for example by `statement_timeout` | `57014` |
| `UnmappableValueException` | The database has an enum label that your schema files do not have | none |

- Every other failure is a plain `QueryExecutionException`.
- `sqlState()` returns the SQLSTATE, or `null` if there is none. The
  `SQLException` of the driver is the cause.
- A `NULL` in a column that your schema files declare `NOT NULL` gives a plain
  `QueryExecutionException` without a SQLSTATE.
- A `null` argument that a method does not accept gives a `NullPointerException`
  before the SQL runs.
- An exception from `toDatabase` of your converter reaches your code unchanged,
  before the SQL runs.

> [!WARNING]
> A `QueryCardinalityException` comes after the statement ran. A write with
> `RETURNING` has then already changed the database, unless you roll it back.

With the Spring Boot starter, you get
[Spring's exceptions](#spring-exceptions) instead.

### Constraint names

`constraintName()` of a `ConstraintViolationException` tells you which
constraint failed, such as `users_email_key`. JDBC has no method for the name,
so give the executor a `ConstraintNameReader` that reads it from the PostgreSQL
driver:

```java
ConstraintNameReader constraintNames =
    e -> e instanceof PSQLException p && p.getServerErrorMessage() != null
        ? p.getServerErrorMessage().getConstraint()
        : null;

QueryExecutor executor = new JdbcQueryExecutor(dataSource, constraintNames);
```

`PSQLException` is in `org.postgresql.util`, so your code needs the driver when
it compiles. In a transaction, give the reader to the executor too:

```java
JdbcTransactions transactions = new JdbcTransactions(
    dataSource,
    connection -> new JdbcQueryExecutor(connection, constraintNames)
);
```

`constraintName()` returns `null` if:

- the executor has no reader
- a `NOT NULL` failed, because PostgreSQL reports no name for it
- the constraint is `DEFERRED` and failed when `JdbcTransactions` committed

The message never contains the name or a value of the row. If the reader throws
an exception, you still get the violation, with that exception as a suppressed
one.

### Failed transactions

`JdbcTransactions` throws a `TransactionException` if it cannot begin, commit,
or close a transaction. It is not a `QueryExecutionException`. If a commit fails
with one of the SQLSTATEs above, you get that exception instead, so you can
catch a `TransactionConflictException` in one place.

## Other classes

The package `org.sqlcj.runtime.type` also has:

- `SqlInterval`, the Java type of an
  [interval](postgresql-types.md#intervals)
- `ValueConverter`, the interface for a
  [type override](postgresql-types.md#type-overrides)
- `ConvertedValue`, `NotNullColumn`, and `SqlRow`, which only the generated code
  calls. Do not use them yourself.

## CDI extension

`sqlcj-cdi` is for [Quarkus](../guides/quarkus.md) and
[Jakarta EE](../guides/jakarta-ee.md). It defines these beans:

| Bean | What it is |
| --- | --- |
| One `QueryExecutor` | A `JdbcQueryExecutor` on the `DataSource` bean without a qualifier. It takes part in the transactions of the container. |
| One bean for each generated repository that a bean injects | A `@Singleton` on that executor |

- An injection point of the type `Instance<UserRepository>` counts too, and so
  does a parameter of an observer method.
- A repository that only `CDI.current().select(...)` asks for is not a bean.
  In Open Liberty, neither is one that only a servlet injects.
- It has no properties of its own.
- A failed call throws the [exceptions](#exceptions) of the runtime.

### Your own beans

| Your application | Result |
| --- | --- |
| Defines a `QueryExecutor` bean | The repositories use yours |
| Defines a bean of a repository class | Your bean is used for that class |
| Has no `DataSource` bean without a qualifier, or several, and no `QueryExecutor` bean | It does not start, and the message says what to do |
| Has a default data source without a URL, or a deactivated one, and no `QueryExecutor` bean | It does not start, and the message of Quarkus says what to do |
| Defines several `QueryExecutor` beans without a qualifier | It does not start, and the message says what to do |

Define an executor yourself if you want the
[names of constraints](#constraint-names) or another `DataSource`.

### Several databases with CDI

The beans of the extension are for one database. For each other one, write a
qualifier, and declare each repository with it in a producer method. This
example is for Quarkus:

```java
@Produces
@Singleton
@Archive
UserRepository archive(@DataSource("archive") AgroalDataSource dataSource) {
    return new UserRepository(new JdbcQueryExecutor(dataSource));
}
```

> [!WARNING]
> `@Named` is not enough. In CDI, a bean that has only a name is also injected
> where no qualifier is written.

## Micronaut module

`sqlcj-micronaut` is for [Micronaut](../guides/micronaut.md). It defines these
beans:

| Bean | What it is |
| --- | --- |
| One `QueryExecutor` | A `JdbcQueryExecutor` on the `DataSource` named `default`, or on the only one if it has another name. It takes part in the transactions of Micronaut. |
| One bean for each generated repository | A `@Singleton` on that executor |

- The repositories become beans while they are compiled, so the project that
  compiles the generated code needs the module on its annotation processor path
  too.
- Without a `DataSource`, or with several and none named `default`, the
  application starts, but the first use of a repository fails.
- It has no properties of its own.
- A failed call throws the [exceptions](#exceptions) of the runtime.

### Replace a bean in Micronaut

To use an executor of your own in place of this one, add `@Primary` and
`@Replaces`:

```java
@Singleton
@Primary
@Replaces(value = QueryExecutor.class, qualifier = Primary.class)
QueryExecutor queryExecutor(DataSource dataSource) {
    return new JdbcQueryExecutor(dataSource, constraintNames);
}
```

For a repository of your own, write its class in place of `QueryExecutor.class`.

> [!WARNING]
> Do not write `@Replaces(QueryExecutor.class)`. It also replaces your executors
> with a name, so the queries for another database can run on the wrong one.

If your bean has no name and does not replace the one of the module, the
application does not start. The message names the class that declares your bean
and says what to do.

### Several databases with Micronaut

The beans of the module are for one database. For each other one, declare each
repository with a name:

```java
@Singleton
@Named("archive")
UserRepository archive(@Named("archive") DataSource dataSource) {
    return new UserRepository(new JdbcQueryExecutor(dataSource));
}
```

`@Transactional` of `jakarta.transaction` does not work for such a repository.
Use `@Transactional("archive")` of `io.micronaut.transaction.annotation`.

## Spring Boot starter

`sqlcj-spring-boot-starter` is for Spring Boot 3.0 or later. The guide
[Spring Boot](../guides/spring-boot.md) shows how to set it up. It defines these
beans:

| Bean | What it is |
| --- | --- |
| One `QueryExecutor` | A `JdbcQueryExecutor` that takes part in Spring's transactions and throws Spring's exceptions |
| One bean for each generated repository | Its name is the full class name, such as `com.example.app.db.repositories.UserRepository` |

- It finds the repositories in the package of your `@SpringBootApplication` class
  and below it, by their annotation `@GeneratedRepository`. Two repositories with
  the same class name in different packages are two beans.
- It has no properties of its own. Your application keeps one `DataSource` bean.
- Outside a transaction, each call uses a connection of its own and is stored at
  once.
- If a commit fails, you get Spring's own exception, because Spring commits.

### When the starter does nothing

| Your application | Result |
| --- | --- |
| Has no `DataSource` bean, or several and none is `@Primary` | No executor and no repositories |
| Defines one `QueryExecutor` bean | The starter's executor is not created. The repositories use yours, which translates no exceptions unless you wrap it. |
| Defines several `QueryExecutor` beans, even if one is `@Primary` | No repositories |
| Defines a bean of a repository class | Your bean is used for that class |
| Generates code outside the package of its `@SpringBootApplication` class | Those repositories are not beans. Add `@Import(UserRepository.class)` to a `@Configuration` class, or change `java.package`. |

The application still starts. If it injects a repository that is not a bean, it
does not start, and the message names the reason and what to do.

To turn the starter off, set this property and
[declare the beans yourself](../guides/spring-boot.md#without-the-starter):

```properties
spring.autoconfigure.exclude=org.sqlcj.spring.boot.autoconfigure.SqlcjAutoConfiguration
```

### Several databases

Declare these beans for each database, with a qualifier for each. This works on
every supported Spring Boot version:

1. a `QueryExecutor`, built as in
   [Without the starter](../guides/spring-boot.md#without-the-starter) on its
   `DataSource`
2. a transaction manager on the plain `DataSource`
3. each of its repositories, in a `@Bean` method that takes its executor

Choose the transaction manager by its qualifier, as in
`@Transactional("second")`. A transaction covers one database: a repository takes
part only in a transaction on the `DataSource` of its executor.

For one of the databases, you can keep the beans of Spring Boot and of the
starter. Declare the beans 1 and 2 of the others, and their `DataSource`, with
`@Bean(defaultCandidate = false)`. This needs Spring Boot 3.4.4 or later. There
are then several executors, so also add the repositories of the first database
with `@Import`.

### JPA

With Spring Boot's JPA support, entities and generated repositories share a
transaction. They are stored together or not at all.

> [!WARNING]
> JPA can delay writing an entity. Call `EntityManager.flush()` before a generated
> query that must see the change.

### Spring exceptions

With the starter, a failed call throws one of these:

| Failure | Exception |
| --- | --- |
| An error of the database | The one that a `JdbcTemplate` on the same `DataSource` throws |
| No connection | The one that Spring's translator chooses, such as `TransientDataAccessResourceException` or `DataAccessResourceFailureException`. A `JdbcTemplate` throws `CannotGetJdbcConnectionException`, which is a subclass of the second one. |
| `:one` found no row | `EmptyResultDataAccessException` |
| `:one` or `:optional` found more than one row | `IncorrectResultSizeDataAccessException` |
| The database has an enum label that your schema files do not have | `TypeMismatchDataAccessException` |
| The database returns `NULL` for a column that your schema files declare `NOT NULL` | `UncategorizedSQLException` |
| `fromDatabase` of your converter throws an exception while a row is read | `QueryExecutionException` of the runtime, with your exception as the cause |

An exception from `toDatabase` of your converter reaches your code unchanged.
sqlcj converts the parameters before the SQL runs.

With PostgreSQL and Spring's default translator:

| SQLSTATE | Exception |
| --- | --- |
| `23505`, a unique value exists | `DuplicateKeyException` |
| `23503`, a foreign key failed | `DataIntegrityViolationException` |
| `40001`, a serialization failure | `CannotAcquireLockException` |

- Spring Boot 3.0.0 throws less exact ones, also from a `JdbcTemplate`:
  `DataIntegrityViolationException` for `23505` and `ConcurrencyFailureException`
  for `40001`. From 3.0.1 on, you get the ones in the table.
- The translator is your `SQLExceptionTranslator` bean, if you have exactly one.
  Otherwise it is the one a `JdbcTemplate` on your `DataSource` uses.
- If the translator knows no exception for an error, you get an
  `UncategorizedSQLException`.
- The cause of a database error is the driver's `SQLException`. The message
  starts with the message of the runtime, which names the query and the
  repository. Spring adds the SQL that ran.
- For the wrong number of rows, the cause is a `QueryCardinalityException`.

`ConstraintViolations.constraintName(e)` tells you which constraint a
`DataAccessException` is about, such as `users_email_key`. The class is in
`org.sqlcj.spring.boot.autoconfigure`. It also reads the exceptions of a
`JdbcTemplate` and of a failed commit. The name is `null` for a `NOT NULL`,
because PostgreSQL reports none, and without the PostgreSQL driver.
