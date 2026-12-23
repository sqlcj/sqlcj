# Runtime

Use this page to look up the classes that the generated code runs on: executors,
transactions, and exceptions. They are in `sqlcj-runtime`, in the package
`org.sqlcj.runtime`.

## Executors

A repository runs its queries through a `QueryExecutor`. `JdbcQueryExecutor` is
the one for JDBC:

```java
UserRepository userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
```

| Constructor | Connection |
| --- | --- |
| `new JdbcQueryExecutor(dataSource)` | Takes a connection for each call and closes it after the call |
| `new JdbcQueryExecutor(connection)` | Uses your connection. It never commits, rolls back, or closes it. |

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
    UsersRow created = userRepository.createUser("Ada Lovelace", "ada@example.com");
    userRepository.createOrder(created.id(), new BigDecimal("9.99"));
    return created;
});
```

- If the callback returns, the transaction is committed. `inTransaction` returns
  the callback's value. `useTransaction` is for a callback without a value.
- If the callback throws, the transaction is rolled back, and you get the same
  exception.
- Create the repositories in the callback, from `transaction.executor()`. A
  repository from outside does not take part in the transaction.
- For plain JDBC, use `transaction.connection()`. Do not commit, roll back, or
  close it, and do not use it after the callback.
- A transaction inside another one is independent and has its own connection.
- To set an isolation level or a savepoint, manage a connection yourself and use
  `new JdbcQueryExecutor(connection)`.

In a Spring application, use `@Transactional` instead; see
[Spring Boot](../spring-boot.md#transactions).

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

A query also needs a function that reads one row:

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
public <T> T queryOne(String repository, String query, String sql,
        List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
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
    connection -> new TimedQueryExecutor(new JdbcQueryExecutor(connection)));
```

## Exceptions

If a call fails, it throws a `QueryExecutionException` or one of its subclasses.
They are in `org.sqlcj.runtime.exception` and are unchecked. The message names
the query and the repository:

```text
Failed to execute query 'CreateUser' in UserRepository
```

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
- A `QueryCardinalityException` comes after the statement ran. A write with
  `RETURNING` has then already changed the database, unless you roll it back.
- A `NULL` in a column that your schema files declare `NOT NULL` gives a plain
  `QueryExecutionException` without a SQLSTATE.
- A `null` argument that a method does not accept gives a `NullPointerException`
  before the SQL runs.

`JdbcTransactions` throws a `TransactionException` if it cannot begin, commit,
or close a transaction. It is not a `QueryExecutionException`. If a commit fails
with one of the SQLSTATEs above, you get that exception instead, so you can
catch a `TransactionConflictException` in one place.

In a Spring application, you get Spring's `DataAccessException` instead; see
[Spring Boot](../spring-boot.md#spring-exceptions).
