package org.sqlcj.cdi;

import org.sqlcj.runtime.QueryExecutor;

import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import javax.sql.DataSource;

/**
 * Looks up what the beans of {@link SqlcjExtension} are built from.
 *
 * <p>Quarkus removes a bean it sees no use of, and it cannot see what the
 * creator of a synthetic bean looks up. The injection points here are that use,
 * and the observer keeps this bean itself, so an application's own executor is
 * kept too.
 */
@Singleton
public class ExecutorDependencies {

    private final Instance<QueryExecutor> queryExecutors;

    private final Instance<DataSource> dataSources;

    @Inject
    public ExecutorDependencies(Instance<QueryExecutor> queryExecutors, Instance<DataSource> dataSources) {
        this.queryExecutors = queryExecutors;
        this.dataSources = dataSources;
    }

    /**
     * Looks the executor up once, so that an application without a usable one
     * fails when it starts and not at its first query. No connection is opened.
     */
    void check(@Observes Startup startup) {
        if (!queryExecutors.isUnsatisfied()) {
            queryExecutor();
        }
    }

    QueryExecutor queryExecutor() {
        if (queryExecutors.isAmbiguous()) {
            throw new IllegalStateException(
                "sqlcj runs the generated repositories on the one QueryExecutor bean without a qualifier, and "
                    + "there are several. Give all but one a qualifier, and declare each repository that uses "
                    + "one of those in a producer method."
            );
        }

        return queryExecutors.get();
    }

    DataSource dataSource() {
        if (dataSources.isUnsatisfied()) {
            throw new IllegalStateException(
                "sqlcj runs the generated repositories on the DataSource bean without a qualifier, and there is "
                    + "none. In Quarkus, configure the default data source. In Jakarta EE, declare a producer "
                    + "field, such as: @Produces @Resource(lookup = \"java:comp/DefaultDataSource\") DataSource "
                    + "dataSource;"
            );
        }

        if (dataSources.isAmbiguous()) {
            throw new IllegalStateException(
                "sqlcj runs the generated repositories on the one DataSource bean without a qualifier, and "
                    + "there are several. Give all but one a qualifier."
            );
        }

        DataSource dataSource = dataSources.get();

        // The bean can be a client proxy, which creates the data source behind it
        // only at the first call. This call makes one that cannot be created, such
        // as one that Quarkus deactivated, fail now. It opens no connection.
        dataSource.toString();

        return dataSource;
    }
}
