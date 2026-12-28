---
description: Run several PostgreSQL writes in one transaction from plain Java, cancel it, or run it again after a conflict.
---

# Transactions

After this page, you can store several writes together or not at all, and run a
transaction again after a conflict.

This page is for plain Java. In a framework, use its `@Transactional`:
[Spring Boot](spring-boot.md#use-a-transaction),
[Quarkus](quarkus.md#use-a-transaction),
[Micronaut](micronaut.md#use-a-transaction), or
[Jakarta EE](jakarta-ee.md#use-a-transaction).

## Run calls in one transaction

Without a transaction, each call is stored on its own. `JdbcTransactions` runs
several calls together:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/OrderService.java -->
```java
public OrdersRow createUserWithOrder(
    String name,
    String email,
    BigDecimal total
) {
    return transactions.inTransaction(transaction -> {
        UserRepository userRepository = new UserRepository(transaction.executor());
        OrderRepository orderRepository =
            new OrderRepository(transaction.executor());
        UsersRow user = userRepository.createUser(name, email);
        return orderRepository.createOrder(user.id(), total);
    });
}
```

If `createOrder` fails, the user is not stored either.

Create `JdbcTransactions` from your `DataSource`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/OrderServiceTest.java -->
```java
OrderService orderService = new OrderService(new JdbcTransactions(dataSource));
```

The transaction is committed when the callback returns.

> [!WARNING]
> Create the repositories inside the callback, from `transaction.executor()`. A
> repository from outside uses another connection, so its writes are not part of
> the transaction.

## Cancel a transaction

Throw an exception. The transaction is rolled back, and the caller gets your
exception:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/OrderService.java -->
```java
public void payOrder(Long id) {
    transactions.useTransaction(transaction -> {
        OrderRepository orderRepository =
            new OrderRepository(transaction.executor());
        if (orderRepository.getOrder(id).status() != OrderStatus.OPEN) {
            throw new IllegalStateException("Order " + id + " is not open");
        }
        orderRepository.setOrderStatus(OrderStatus.PAID, id);
    });
}
```

`useTransaction` is for a callback that returns nothing. A callback can also
throw a checked exception, and the method then throws the same type.

## Run it again after a conflict

Two transactions can get in each other's way. PostgreSQL then stops one of them,
and you get a `TransactionConflictException`. Run the whole transaction again:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/main/java/com/example/app/OrderService.java -->
```java
for (int attempt = 1;; attempt++) {
    try {
        payOrder(id);
        return;
    } catch (TransactionConflictException e) {
        if (attempt == 3) {
            throw e;
        }
    }
}
```

- Put the `try` around the transaction, not inside the callback.
- A conflict at the commit gives the same exception.

> [!WARNING]
> The callback runs more than once, so do not send an email in it.

A deadlock is a conflict too, at every isolation level. By default, PostgreSQL
does not report that another transaction changed the order between the read and
the write. To get a conflict for that, use the isolation level `SERIALIZABLE`.
With the driver's `PGSimpleDataSource`, you can set it for all connections:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/OrderServiceTest.java -->
```java
dataSource.setOptions("-c default_transaction_isolation=serializable");
```

## Next steps

- [Transactions](../reference/runtime.md#transactions) in the reference:
  savepoints, nested transactions, and plain JDBC.
- [Exceptions](../reference/runtime.md#exceptions): what a call can throw.
