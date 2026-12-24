package com.example.config;

import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.spring.boot.autoconfigure.ExceptionTranslatingQueryExecutor;

import javax.sql.DataSource;

/*
 * What an application declares when it does not use the starter's
 * auto-configuration. It is outside the package of App, whose component scan
 * must not find it.
 */
@Configuration
@Import({UserRepository.class, OrderRepository.class})
public class SqlcjConfiguration {
    @Bean
    QueryExecutor queryExecutor(DataSource dataSource) {
        return new ExceptionTranslatingQueryExecutor(
            new JdbcQueryExecutor(
                new TransactionAwareDataSourceProxy(dataSource)
            ),
            new JdbcTemplate(dataSource).getExceptionTranslator()
        );
    }
}
