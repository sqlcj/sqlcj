package org.sqlcj.cdi;

import org.sqlcj.runtime.QueryExecutor;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;

/**
 * Creates a generated repository, whose one public constructor takes the
 * executor.
 */
public final class RepositoryCreator implements SyntheticBeanCreator<Object> {

    /** Called by the container. */
    public RepositoryCreator() {
    }

    @Override
    public Object create(Instance<Object> lookup, Parameters parameters) {
        Class<?> repository = parameters.get(SqlcjExtension.REPOSITORY, Class.class);
        QueryExecutor executor = lookup.select(ExecutorDependencies.class).get().queryExecutor();

        try {
            return repository.getConstructor(QueryExecutor.class).newInstance(executor);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to create the generated repository " + repository.getName(), e);
        }
    }
}
