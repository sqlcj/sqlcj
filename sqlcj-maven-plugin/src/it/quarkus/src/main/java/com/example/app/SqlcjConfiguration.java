package com.example.app;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import javax.sql.DataSource;

@Singleton
public class SqlcjConfiguration {
    @Produces
    @Singleton
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new JdbcQueryExecutor(dataSource);
    }

    @Produces
    @Singleton
    UserRepository userRepository(QueryExecutor queryExecutor) {
        return new UserRepository(queryExecutor);
    }

    @Produces
    @Singleton
    OrderRepository orderRepository(QueryExecutor queryExecutor) {
        return new OrderRepository(queryExecutor);
    }
}
