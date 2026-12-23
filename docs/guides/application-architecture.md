# Application architecture

After this page, you know where the code that sqlcj generates belongs in your
application.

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

The `db` package is generated into your build directory. The tree shows it where
your code sees it, inside the persistence adapter.

Set that package in `sqlcj.yaml`:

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
            .map(usersRow -> new User(usersRow.id(), usersRow.name(), usersRow.email()));
    }
}
```

Use `UserRepository` and `UsersRow` only in this adapter. `UserService` knows the
port and `User`, so a change to a table stops at the adapter.
