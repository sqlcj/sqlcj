# Spring Boot

Generated code depends on the sqlcj runtime alone, so a generated repository is
an ordinary Java object in a Spring application: it runs its queries through the
`org.sqlcj.runtime.QueryExecutor` it was constructed with. All a Spring
application decides is which executor that is and how the repositories become
beans, and the `org.sqlcj:sqlcj-spring-boot-starter` decides both.

The starter is for Spring Boot 4 and Java 17, is released at the runtime's
version, and is verified against Spring Boot 4.0.9 and 4.1.2.

The examples use one entry named `Author`, with the top-level package
`com.example.app.db`, over this schema:

```sql
CREATE TABLE authors
(
    id         BIGSERIAL PRIMARY KEY,
    name       VARCHAR(255) NOT NULL,
    bio        TEXT,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE books
(
    id        BIGSERIAL PRIMARY KEY,
    author_id BIGINT       NOT NULL REFERENCES authors (id),
    title     VARCHAR(255) NOT NULL
);
```

and these queries:

```sql
-- name: CreateAuthor :one
INSERT INTO authors (name, bio)
VALUES (:name, :bio)
RETURNING *;

-- name: InsertBooks :batchexec
INSERT INTO books (author_id, title)
VALUES (:authorId, :title);

-- name: ListAuthorBooks :many
SELECT a.name, b.title
FROM authors a
         JOIN books b ON b.author_id = a.id
ORDER BY a.id, b.id;
```

## The starter

```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-spring-boot-starter</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

The starter is the application's only sqlcj dependency: it brings
`sqlcj-runtime`, which the generated sources compile against, and
`spring-boot-starter-jdbc`, which brings Spring Boot's data source and
transaction support. Two bills of materials are imported, Spring Boot's and
sqlcj's, so each decides the versions of its own artifacts, and generation stays
the Maven plugin's `generate` goal exactly as in a plain application:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-dependencies</artifactId>
            <version>${spring-boot.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-bom</artifactId>
            <version>${sqlcj.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

The starter then defines, after Spring Boot's own data source
auto-configuration:

- one `QueryExecutor` bean, a `JdbcQueryExecutor` over a
  `TransactionAwareDataSourceProxy` of the application's `DataSource`, so every
  generated operation runs on the connection of the Spring-managed transaction
  it finds itself in, and on a connection of its own when there is none. The
  proxy is not registered as a bean, so the application keeps exactly one
  `DataSource` candidate. That executor is wrapped in an
  `ExceptionTranslatingQueryExecutor`; see
  [Spring exceptions](#spring-exceptions).
- one singleton bean per class sqlcj generated in the application's
  auto-configuration packages — the package of the `@SpringBootApplication`
  class and the packages below it — registered under its fully qualified class
  name. The generator marks every repository with `@GeneratedRepository`, which
  is how the starter finds them; a row record and a generated enum carry no
  marker and are not registered. When the entries of `sqlcj.yaml` generate into
  [several packages](writing-queries.md#one-package-per-domain), the repositories
  of each one are registered, equally named ones included.

The starter adds no configuration property of its own: the database is
configured by Spring Boot's own `spring.datasource.*` properties.

```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/library
spring.datasource.username=library
spring.datasource.password=library
```

It backs off where an application has decided something itself:

- The executor is defined only when exactly one `DataSource` candidate
  qualifies: one `DataSource` bean, or several of which one is `@Primary`. With
  two candidates and none primary, or with no `DataSource` at all, the
  application starts with no sqlcj executor and no registered repository, rather
  than with repositories bound to a database nobody chose.
- An application's own `QueryExecutor` bean replaces the starter's, and the
  repositories are then registered over that executor instead.
- No repository is registered at all unless the context holds exactly one
  `QueryExecutor` bean definition, counting primary, fallback, and non-default
  candidates alike.
- A repository type the application declares itself keeps that declaration.
- A `java.package` outside the auto-configuration packages is never scanned,
  whether it is the top-level one or an entry's own.
  Such an application registers its repositories with
  `@Import(AuthorRepository.class)` on a `@Configuration` class, or moves the
  generated package under its own.
- `spring.autoconfigure.exclude=org.sqlcj.spring.boot.autoconfigure.SqlcjAutoConfiguration`
  turns the whole thing off, and the application declares both itself; see
  [Without the starter](#without-the-starter).

An application that asks for a repository the starter did not register fails to
start, as it would for any missing bean, and the startup report names the
starter's own decision that left it unregistered and the fix for it, in place of
Spring Boot's generic `Consider defining a bean of type ...`.

## Injected repositories

A generated repository is injected like any other bean, and the application
declares neither a `@Bean` for it nor an `@Import`:

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.repositories.AuthorRepository.InsertBooksParams;
import com.example.app.db.rows.AuthorsRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class LibraryService {

    private final AuthorRepository authors;

    public LibraryService(AuthorRepository authors) {
        this.authors = authors;
    }

    @Transactional
    public AuthorsRow createWithBooks(String name, String bio, List<String> titles) {
        AuthorsRow author = authors.createAuthor(name, bio);

        authors.insertBooks(titles.stream()
            .map(title -> new InsertBooksParams(author.id(), title))
            .toList());

        return author;
    }

    @Transactional
    public void createAndFail(String name) {
        AuthorsRow author = authors.createAuthor(name, null);

        authors.insertBooks(List.of(new InsertBooksParams(author.id(), "Never stored")));

        throw new IllegalStateException("the application rolls this transaction back");
    }
}
```

## Transactions

A `@Transactional` method commits or rolls back every generated write it made,
because the executor reaches the transaction's connection through the proxy.
`createWithBooks` above commits its author and that author's books together,
while `createAndFail` makes the same two writes and then throws, so neither is
stored:

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.repositories.AuthorRepository.InsertBooksParams;
import com.example.app.db.rows.AuthorsRow;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;

@SpringBootApplication
public class App {

    public static void main(String[] args) {
        try (ConfigurableApplicationContext context = SpringApplication.run(App.class, args)) {
            AuthorRepository authors = context.getBean(AuthorRepository.class);
            LibraryService library = context.getBean(LibraryService.class);

            AuthorsRow ada = library.createWithBooks("Ada Lovelace", "First programmer", List.of("Note G"));

            System.out.println("committed: " + ada.id() + " " + authors.listAuthorBooks());

            try {
                library.createAndFail("Temporary Author");
            } catch (IllegalStateException e) {
                System.out.println("rolled back: " + e.getMessage());
            }

            try {
                authors.insertBooks(List.of(new InsertBooksParams(-1L, "No author")));
            } catch (DataIntegrityViolationException e) {
                System.out.println("translated: " + e.getClass().getSimpleName());
            }

            System.out.println("books after the rollback: " + authors.listAuthorBooks().size());
        }
    }
}
```

`mvn spring-boot:run` generates, compiles, and runs it, and prints these lines
among Spring Boot's own:

```text
committed: 1 [ListAuthorBooksResult[name=Ada Lovelace, title=Note G]]
rolled back: the application rolls this transaction back
translated: DataIntegrityViolationException
books after the rollback: 1
```

- A write made straight through the repository bean, outside any
  `@Transactional` method, is committed on its own connection.
- Spring Boot's JPA support shares the transaction: an entity write and a
  generated write inside one `@Transactional` method are committed or rolled
  back together. A pending JPA change is visible to a generated read only after
  `EntityManager.flush()`, because a generated read reaches the database rather
  than the persistence context.
- The runtime's own `JdbcTransactions` helper is not used inside a
  Spring-managed transaction: it obtains a connection of its own, so its work
  would be a second, independent transaction.
- A commit failure of a Spring-managed transaction is Spring's own exception,
  because Spring commits that transaction.

## Spring exceptions

A generated operation on the starter's executor fails with the
`org.springframework.dao.DataAccessException` that a `JdbcTemplate` over the
same `DataSource` raises for the same failure. So an application's existing
handlers, retry rules, and rollback rules treat a generated repository as they
treat the rest of its data layer:

| What failed | What the operation raises |
| --- | --- |
| a statement, a batch, or the connection either needed | exactly what the translator builds from the driver's `SQLException`, or `UncategorizedSQLException` when it builds none, as from `JdbcTemplate` |
| a `:one` read that matched no row | `EmptyResultDataAccessException` |
| a `:one` or `:optional` read that matched more rows than it allows | `IncorrectResultSizeDataAccessException` |
| a value the generated API cannot represent | `TypeMismatchDataAccessException` |
| a row mapper's own exception | the runtime's `QueryExecutionException`, unchanged, as `JdbcTemplate` lets a row mapper's exception through |

Over PostgreSQL and Spring's own SQLSTATE translation, that makes `23505` a
`DuplicateKeyException`, `23503` a `DataIntegrityViolationException`, and
`40001` a `CannotAcquireLockException`. The cause is the driver's
`SQLException`, as from `JdbcTemplate`, so a handler that reads the constraint
name off a `PSQLException` works unchanged; for a cardinality failure the cause
is the runtime's `QueryCardinalityException`. The message begins with the
runtime's, which names the query and its repository, and Spring appends the SQL
and the driver's message:

```text
Failed to execute query 'CreateAuthor' in AuthorRepository; SQL [INSERT INTO authors ...]; ERROR: duplicate key value violates unique constraint "authors_name_key"
```

The translator is the one Spring Boot's own `JdbcTemplate` uses: the
application's `SQLExceptionTranslator` bean when it defines exactly one, and
otherwise the translator a `JdbcTemplate` over the application's `DataSource`
chooses. So one database error raises one class from a generated repository and
from `JdbcTemplate` alike. Without the starter nothing is translated and the
runtime's own exceptions reach the caller; see
[Runtime exceptions](writing-queries.md#runtime-exceptions).

## Without the starter

A Spring Framework application, a Spring Boot 3 application, and a Spring Boot
application that excludes the auto-configuration declare the executor and the
repositories themselves. Their sqlcj dependency is `org.sqlcj:sqlcj-runtime`,
beside a PostgreSQL driver and Spring's JDBC and transaction support, which is
`spring-boot-starter-jdbc` in a Spring Boot application:

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.spring.boot.autoconfigure.ExceptionTranslatingQueryExecutor;

import javax.sql.DataSource;

@Configuration(proxyBeanMethods = false)
@Import(AuthorRepository.class)
public class SqlcjConfiguration {

    @Bean
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new ExceptionTranslatingQueryExecutor(
            new JdbcQueryExecutor(new TransactionAwareDataSourceProxy(dataSource)),
            new JdbcTemplate(dataSource).getExceptionTranslator()
        );
    }
}
```

- One executor serves every repository, and it is built over a
  `TransactionAwareDataSourceProxy` exactly as the starter builds its own. An
  executor over the plain `DataSource` would obtain a connection of its own, so
  each of its writes would be committed at once and would survive the rollback
  of the transaction it ran in.
- `@Import` registers each generated repository under its fully qualified class
  name, wherever its package sits, and each is built from the one
  `QueryExecutor` bean. Component scanning is no alternative: generated classes
  carry no Spring stereotype, so a scan never finds them. One `@Bean` method per
  repository works as well.
- The `ExceptionTranslatingQueryExecutor` wrapper is what gives this executor
  the `DataAccessException` the starter's raises; dropping it leaves the
  runtime's own exceptions. It is part of the starter artifact, which an
  application that excludes the auto-configuration still has on its class path;
  an application on the runtime alone leaves the wrapper out.
- The transaction manager keeps the plain `DataSource`; only the `DataSource`
  handed to the executor is wrapped. A Spring Boot application has that manager
  auto-configured, and a Spring Framework application declares a
  `JdbcTransactionManager` over the `DataSource` itself and turns
  `@Transactional` on with `@EnableTransactionManagement`.

For several databases the same two beans are repeated per database: one
qualified executor over a `TransactionAwareDataSourceProxy` of that database's
`DataSource`, one qualified transaction manager over the plain one, and one
`@Bean` per repository over its own database's executor. Each transaction covers
one database, because a repository takes part only in a transaction of the
`DataSource` its executor was built over.
