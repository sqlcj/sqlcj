package org.sqlcj.cdi;

import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;

/** Creates the executor of an application that declares none itself. */
public final class QueryExecutorCreator implements SyntheticBeanCreator<QueryExecutor> {

    /** Called by the container. */
    public QueryExecutorCreator() {
    }

    @Override
    public QueryExecutor create(Instance<Object> lookup, Parameters parameters) {
        return new JdbcQueryExecutor(lookup.select(ExecutorDependencies.class).get().dataSource());
    }
}
