package org.sqlcj;

import org.testcontainers.utility.DockerImageName;

/**
 * The PostgreSQL major version the database tests run on, which is 16 unless
 * {@code -Dsqlcj.test.postgresVersion=18} or the like names another one.
 */
public final class TestPostgres {

    public static final int VERSION = Integer.getInteger("sqlcj.test.postgresVersion", 16);

    public static final DockerImageName IMAGE = DockerImageName.parse("postgres:" + VERSION + "-alpine");

    private TestPostgres() {
    }
}
