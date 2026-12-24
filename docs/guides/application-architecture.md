---
description: Decide where generated database code belongs in a Java application, from simple layers to hexagonal and microservices.
---

# Application architecture

After this page, you know where the code that sqlcj generates belongs in your
application.

| Layout | Choose it when |
| --- | --- |
| [Layered](#layered) | You build one application, and its services can use the rows of the database directly. |
| [N-tier](#n-tier) | You want a build module for each tier, so that only one of them holds the SQL. |
| [Hexagonal](#hexagonal) | Your business logic should not depend on the database. |
| [Domain-driven design](#domain-driven-design) | Parts of your business use the same data, but each has its own model of it. |
| [Modular monolith](#modular-monolith) | You want separate modules with their own tables, but one application to deploy. |
| [Microservices](#microservices) | Teams deploy their services separately, and each service has its own database. |

The simplest layout that fits is the right one. Start with layered, and change it
when you have a reason.

Two things are the same in every layout:

- Each `sqlcj.yaml` generates into the build directory. The trees show the
  generated package where your code sees it.
- Every generated type is `public`. sqlcj does not stop one part of your
  application from using the rows of another. Keeping them inside is a rule of
  your own.

## Layered

Choose this layout for a first or a small application. Controllers call services,
and services call the generated repositories.

```text
src/main/java/com/example/app
├── controller
│   └── UserController.java
├── service
│   └── UserService.java
└── db                              (generated)
    ├── repositories
    │   └── UserRepository.java
    └── rows
        └── UsersRow.java
```

One package holds all the generated code:

<!-- example: sqlcj-maven-plugin/src/it/architecture/layered/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/queries.sql
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

The service calls the repository and returns its row:

<!-- example: sqlcj-maven-plugin/src/it/architecture/layered/src/main/java/com/example/app/service/UserService.java -->
```java
public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public UsersRow getByEmail(String email) {
        return userRepository.findUserByEmail(email)
            .orElseThrow(() -> new IllegalArgumentException(
                "No user has the email " + email
            ));
    }
}
```

You write no class for a user, because `UsersRow` is one. If your services need a
model that differs from the table, look at [hexagonal](#hexagonal).

## N-tier

Choose this layout when each tier is a module of your build. `web` depends on
`service`, and `service` depends on `data-access`.

```text
n-tier
├── web
│   └── src/main/java/com/example/app/web/UserController.java
├── service
│   └── src/main/java/com/example/app/service/UserService.java
└── data-access
    ├── sqlcj.yaml
    ├── sql
    │   ├── queries.sql
    │   └── schema.sql
    └── com/example/app/db          (generated)
        ├── repositories/UserRepository.java
        └── rows/UsersRow.java
```

Put `sqlcj.yaml`, the SQL files, and the sqlcj plugin only in `data-access`:

<!-- example: sqlcj-maven-plugin/src/it/architecture/n-tier/data-access/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/queries.sql
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

The service uses the generated classes from the `data-access` module:

<!-- example: sqlcj-maven-plugin/src/it/architecture/n-tier/service/src/main/java/com/example/app/service/UserService.java -->
```java
public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public List<String> listNames() {
        return userRepository.listUsers()
            .stream()
            .map(UsersRow::name)
            .toList();
    }
}
```

`UserController` gets names from the service, not rows. The same layout works
with Gradle subprojects. There, change `out` to `build/generated-sources/sqlcj`.

## Hexagonal

Choose this layout when your business logic should not depend on the database.
Your application defines a port, and an adapter implements it with the generated
code.

```text
src/main/java/com/example/app
├── domain
│   └── User.java
├── application
│   ├── UserPersistencePort.java
│   └── UserService.java
└── adapter
    └── persistence
        ├── UserPersistenceAdapter.java
        └── db                              (generated)
            ├── repositories
            │   └── UserRepository.java
            └── rows
                └── UsersRow.java
```

Set the `db` package in `sqlcj.yaml`:

<!-- example: sqlcj-maven-plugin/src/it/architecture/hexagonal/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/queries.sql
java:
  package: com.example.app.adapter.persistence.db
  out: target/generated-sources/sqlcj
```

The adapter calls the generated repository and turns each `UsersRow` into your
own `User`:

<!-- example: sqlcj-maven-plugin/src/it/architecture/hexagonal/src/main/java/com/example/app/adapter/persistence/UserPersistenceAdapter.java -->
```java
public class UserPersistenceAdapter implements UserPersistencePort {
    private final UserRepository userRepository;

    public UserPersistenceAdapter(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    public Optional<User> findByEmail(String email) {
        return userRepository.findUserByEmail(email)
            .map(usersRow -> new User(
                usersRow.id(),
                usersRow.name(),
                usersRow.email()
            ));
    }
}
```

Use `UserRepository` and `UsersRow` only in this adapter. `UserService` knows the
port and `User`, so a change to a table stops at the adapter.

## Domain-driven design

Choose this layout when parts of your business see the same data differently. To
the `account` context, a row of `users` is a user who signs in. To the `ordering`
context, it is a customer.

```text
src/main/java/com/example/app
├── account
│   ├── domain
│   │   ├── User.java
│   │   └── UserStore.java
│   └── infrastructure
│       ├── JdbcUserStore.java
│       └── db                      (generated: UserRepository, UsersRow)
└── ordering
    ├── domain
    │   ├── Customer.java
    │   └── CustomerStore.java
    └── infrastructure
        ├── JdbcCustomerStore.java
        └── db                      (generated: CustomerRepository, UsersRow)
```

Give each context an entry and a package of its own:

<!-- example: sqlcj-maven-plugin/src/it/architecture/domain-driven-design/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/account.sql
    java:
      package: com.example.app.account.infrastructure.db
  - name: Customer
    schema: sql/schema.sql
    queries: sql/ordering.sql
    java:
      package: com.example.app.ordering.infrastructure.db
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

Both entries read `users`, so each package has its own `UsersRow`. The top-level
`java.package` is required, although no entry uses it here.

The domain of `ordering` declares the interface `CustomerStore`. Its
infrastructure implements it and turns each row into a `Customer`:

<!-- example: sqlcj-maven-plugin/src/it/architecture/domain-driven-design/src/main/java/com/example/app/ordering/infrastructure/JdbcCustomerStore.java -->
```java
public class JdbcCustomerStore implements CustomerStore {
    private final CustomerRepository customerRepository;

    public JdbcCustomerStore(CustomerRepository customerRepository) {
        this.customerRepository = customerRepository;
    }

    @Override
    public Optional<Customer> findById(long id) {
        return customerRepository.findCustomer(id)
            .map(usersRow -> new Customer(usersRow.id(), usersRow.name()));
    }
}
```

`JdbcUserStore` does the same with `User` in `account`. Keep the generated types
in `infrastructure`, so that the domain knows only its own model.

## Modular monolith

Choose this layout when you want clear modules in one application. Each module
owns its tables, and other modules ask its service.

```text
modular-monolith
├── sqlcj.yaml
├── sql
│   ├── order-queries.sql
│   ├── order-schema.sql
│   ├── user-queries.sql
│   └── user-schema.sql
└── src/main/java/com/example/app
    ├── order
    │   ├── OrderService.java
    │   └── db                      (generated: OrderRepository, OrdersRow)
    └── user
        ├── UserService.java
        └── db                      (generated: UserRepository, UsersRow)
```

Give each module an entry, a package, and a schema file of its own:

<!-- example: sqlcj-maven-plugin/src/it/architecture/modular-monolith/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: User
    schema: sql/user-schema.sql
    queries: sql/user-queries.sql
    java:
      package: com.example.app.user.db
  - name: Order
    schema: sql/order-schema.sql
    queries: sql/order-queries.sql
    java:
      package: com.example.app.order.db
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

`OrderService` needs the ID of a user. It calls `UserService`, never
`UserRepository`:

<!-- example: sqlcj-maven-plugin/src/it/architecture/modular-monolith/src/main/java/com/example/app/order/OrderService.java -->
```java
public OrdersRow createOrder(String email, BigDecimal total) {
    long userId = userService.getIdByEmail(email);
    return orderRepository.createOrder(userId, total);
}
```

The separate schema files help you keep this rule. `users` is not in
`order-schema.sql`, so `SELECT * FROM users` in `order-queries.sql` stops the
build. The same is true for `users` in a join or a subquery, because sqlcj checks
[every table name](../reference/supported-sql.md#which-names-sqlcj-checks).

A foreign key to `users` still works in `order-schema.sql`, because sqlcj does not
look up the table that `REFERENCES` names.

## Microservices

Choose this layout when services are deployed separately and each has its own
database.

```text
microservices
├── order-service
│   ├── sqlcj.yaml
│   ├── sql                         (queries.sql, schema.sql)
│   └── src/main/java/com/example/order
│       ├── OrderService.java
│       ├── UserClient.java
│       └── db                      (generated: OrderRepository, OrdersRow)
└── user-service
    ├── sqlcj.yaml
    ├── sql                         (queries.sql, schema.sql)
    └── src/main/java/com/example/user
        ├── UserService.java
        └── db                      (generated: UserRepository, UsersRow)
```

Each service has its own `sqlcj.yaml` and its own schema. This is the file of
`order-service`:

<!-- example: sqlcj-maven-plugin/src/it/architecture/microservices/order-service/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: Order
    schema: sql/schema.sql
    queries: sql/queries.sql
java:
  package: com.example.order.db
  out: target/generated-sources/sqlcj
```

The file of `user-service` has the entry `User` and the package
`com.example.user.db`. Do not share generated code between services. With
shared code, a change to one database changes both services.

The `users` table is in another database, so `orders.user_id` has no foreign key:

<!-- example: sqlcj-maven-plugin/src/it/architecture/microservices/order-service/sql/schema.sql -->
```sql
CREATE TABLE orders
(
    id      BIGSERIAL      PRIMARY KEY,
    user_id BIGINT         NOT NULL,
    total   NUMERIC(10, 2) NOT NULL
);
```

Instead, `OrderService` asks `UserClient`, an interface of its own:

<!-- example: sqlcj-maven-plugin/src/it/architecture/microservices/order-service/src/main/java/com/example/order/OrderService.java -->
```java
public OrdersRow createOrder(long userId, BigDecimal total) {
    if (!userClient.userExists(userId)) {
        throw new IllegalArgumentException("No user has the ID " + userId);
    }
    return orderRepository.createOrder(userId, total);
}
```

Implement `UserClient` with a call to `user-service`, for example over HTTP.

## Next steps

- [Packages](../reference/configuration.md#packages) in the reference: the rules
  for entries with their own package.
- [Spring Boot](spring-boot.md): inject the generated repositories.
- [Testing](testing.md): test your queries and your services.
