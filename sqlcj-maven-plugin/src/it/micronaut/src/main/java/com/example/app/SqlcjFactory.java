package com.example.app;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import io.micronaut.context.annotation.Factory;
import jakarta.inject.Singleton;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import javax.sql.DataSource;

@Factory
public class SqlcjFactory {
    @Singleton
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new JdbcQueryExecutor(dataSource);
    }

    @Singleton
    UserRepository userRepository(QueryExecutor queryExecutor) {
        return new UserRepository(queryExecutor);
    }

    @Singleton
    OrderRepository orderRepository(QueryExecutor queryExecutor) {
        return new OrderRepository(queryExecutor);
    }
}
