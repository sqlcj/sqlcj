package org.sqlcj.micronaut;

import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import jakarta.inject.Singleton;
import javax.sql.DataSource;

/** Creates the executor the generated repositories run on. */
@Factory
final class SqlcjFactory {

    /**
     * With several data sources, Micronaut injects the one named
     * {@code default}. An application replaces the bean with a
     * {@code @Primary} one that has
     * {@code @Replaces(value = QueryExecutor.class, qualifier = Primary.class)}.
     * Without the qualifier, it would replace its own named executors too.
     */
    @Singleton
    @Primary
    @Requires(beans = DataSource.class)
    QueryExecutor sqlcjQueryExecutor(DataSource dataSource) {
        return new JdbcQueryExecutor(dataSource);
    }
}
