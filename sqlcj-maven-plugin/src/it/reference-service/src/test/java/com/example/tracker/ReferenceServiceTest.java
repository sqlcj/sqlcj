package com.example.tracker;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.QueryExecutor;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs every query of {@code sql/queries.sql} on the oldest and the newest
 * supported PostgreSQL, in plain Java and in Spring Boot. Each run has a server
 * of its own, because the migrations create a role, which a server has once.
 */
class ReferenceServiceTest {

    private static final String QUERY_NAME = "-- name:";

    /** The names of the queries that returned. */
    private final Set<String> returned = new TreeSet<>();

    @ParameterizedTest
    @ValueSource(ints = {15, 19})
    void runsEveryQueryInPlainJava(int version) throws Exception {
        try (PostgreSQLContainer<?> postgres = start(version)) {
            PGSimpleDataSource dataSource = new PGSimpleDataSource();

            dataSource.setUrl(postgres.getJdbcUrl());
            dataSource.setUser(postgres.getUsername());
            dataSource.setPassword(postgres.getPassword());

            Flyway.configure()
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .dataSource(dataSource)
                .locations("filesystem:sql/migrations")
                .load()
                .migrate();

            JdbcTransactions transactions = new JdbcTransactions(
                dataSource,
                connection -> new RecordingQueryExecutor(new JdbcQueryExecutor(connection), returned)
            );

            runEveryQuery(version, new JdbcTrackerTransactions(transactions), dataSource);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 19})
    void runsEveryQueryInSpringBoot(int version) throws Exception {
        SpringApplication application = new SpringApplication(TrackerApplication.class);

        application.addInitializers(
            context -> context.getBeanFactory().addBeanPostProcessor(new RecordingPostProcessor(returned))
        );

        try (
            PostgreSQLContainer<?> postgres = start(version);
            ConfigurableApplicationContext context = application.run(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword()
            )
        ) {
            runEveryQuery(version, context.getBean(TrackerTransactions.class), context.getBean(DataSource.class));
        }
    }

    /** Wraps the executor the starter registers. */
    private record RecordingPostProcessor(Set<String> returned) implements BeanPostProcessor {

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            return bean instanceof QueryExecutor executor
                ? new RecordingQueryExecutor(executor, returned)
                : bean;
        }
    }

    private static PostgreSQLContainer<?> start(int version) {
        PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:" + version + "-alpine");

        postgres.start();

        return postgres;
    }

    private void runEveryQuery(
        int version,
        TrackerTransactions transactions,
        DataSource dataSource
    ) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertEquals(version, connection.getMetaData().getDatabaseMajorVersion());
        }

        new TrackerFlows(transactions, dataSource).run();

        assertEquals(queryNames(), returned);
    }

    private static Set<String> queryNames() throws Exception {
        try (Stream<String> lines = Files.lines(Path.of("sql/queries.sql"))) {
            return lines
                .filter(line -> line.startsWith(QUERY_NAME))
                .map(line -> line.substring(QUERY_NAME.length()).trim().split(" ")[0])
                .collect(Collectors.toCollection(TreeSet::new));
        }
    }
}
