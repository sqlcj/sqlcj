package com.example.app;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Deploys the application to a server and calls it over HTTP. The rows are
 * counted over a connection of the test's own, so only what is committed
 * counts.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ServerTest {

    private static final int HTTP = 8080;

    /** The committed rows of each table. */
    record Stored(long users, long orders, long notes) {
    }

    private final Network network = Network.newNetwork();

    private final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
        .withNetwork(network)
        .withNetworkAliases("postgres")
        .withDatabaseName("shop")
        .withUsername("shop")
        .withPassword("secret")
        .withCopyFileToContainer(
            MountableFile.forHostPath("sql/migrations/V1__create_users_and_orders.sql"),
            "/docker-entrypoint-initdb.d/V1__create_users_and_orders.sql"
        );

    private final GenericContainer<?> server;

    private final HttpClient http = HttpClient.newHttpClient();

    /** @param deployments the directory in which the server looks for the WAR */
    ServerTest(ImageFromDockerfile image, String deployments) {
        server = new GenericContainer<>(image.withFileFromPath("postgresql.jar", driver()))
            .withNetwork(network)
            .withExposedPorts(HTTP)
            .withCopyFileToContainer(MountableFile.forHostPath("target/shop.war"), deployments + "/shop.war")
            .waitingFor(
                Wait.forHttp("/shop/api/one-instance")
                    .withMethod("POST")
                    .withStartupTimeout(Duration.ofMinutes(2))
            );
    }

    @BeforeAll
    void start() {
        postgres.start();
        server.start();
    }

    @AfterAll
    void stop() {
        server.stop();
        postgres.stop();
        network.close();
    }

    @BeforeEach
    void empty() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            // Fails instead of waiting for a transaction that was left open.
            statement.execute("SET lock_timeout = '5s'");
            statement.execute("TRUNCATE users, orders, notes");
        }
    }

    @Test
    void shouldInjectOneRepository() throws Exception {
        assertEquals("true", call("one-instance"));
    }

    @Test
    void shouldStoreTheWritesOfAMethodThatEndsNormally() throws Exception {
        assertEquals("Ada", call("order"));
        assertEquals(new Stored(1, 1, 0), stored());
    }

    @Test
    void shouldUndoTheWritesOfAMethodThatFails() throws Exception {
        assertEquals("QueryExecutionException", call("rejected-order"));
        assertEquals(new Stored(0, 0, 0), stored());
        assertEquals("Failure", call("writes-in-transaction"));
        assertEquals(new Stored(0, 0, 0), stored());

        // The same writes stay without the transaction.
        assertEquals("Failure", call("writes-without-transaction"));
        assertEquals(new Stored(1, 1, 0), stored());
    }

    /** Open Liberty refuses the commit of a batch in its transaction. */
    @Test
    void shouldStoreABatchWithItsTransaction() throws Exception {
        assertEquals("2", call("committed-batch"));
        assertEquals(new Stored(2, 0, 0), stored());
    }

    /** A batch commits on its own only outside a transaction. */
    @Test
    void shouldUndoABatchAfterALaterFailure() throws Exception {
        assertEquals("Failure", call("batch-in-transaction"));
        assertEquals(new Stored(0, 0, 0), stored());
        assertEquals("Failure", call("batch-without-transaction"));
        assertEquals(new Stored(2, 0, 0), stored());
    }

    /** The pool hands out the connection of the batch again. */
    @Test
    void shouldCommitASingleWriteAfterABatchInATransaction() throws Exception {
        assertEquals("Failure", call("batch-in-transaction"));
        assertEquals("true", call("register"));
        assertEquals(new Stored(1, 0, 0), stored());

        empty();

        assertEquals("2", call("committed-batch"));
        empty();
        assertEquals("true", call("register"));
        assertEquals(new Stored(1, 0, 0), stored());
    }

    @Test
    void shouldTreatABatchAfterAWriteAsOneTransaction() throws Exception {
        assertEquals("Failure", call("failed-batch-after-write"));
        assertEquals(new Stored(0, 0, 0), stored());
        assertEquals("2", call("batch-after-write"));
        assertEquals(new Stored(3, 1, 0), stored());
    }

    @Test
    void shouldShareATransactionWithJpa() throws Exception {
        assertEquals("Failure", call("failed-jpa"));
        assertEquals(new Stored(0, 0, 0), stored());
        assertEquals("1", call("jpa"));
        assertEquals(new Stored(1, 0, 1), stored());
    }

    @Test
    void shouldReportAValueThatExists() throws Exception {
        assertEquals("true", call("register"));
        assertEquals("false", call("register"));
        assertEquals(new Stored(1, 0, 0), stored());
    }

    /**
     * The pools hold 20 connections in WildFly and 50 in Open Liberty, fewer
     * than the calls that fail here, so keeping each one would block a call.
     */
    @Test
    void shouldGiveBackEveryConnectionAfterFailures() throws Exception {
        for (int i = 0; i < 60; i++) {
            assertEquals("Failure", call("writes-in-transaction"));
            assertEquals("Failure", call("batch-in-transaction"));
            assertEquals("QueryExecutionException", call("rejected-order"));
        }

        assertEquals("Ada", call("order"));
    }

    /** Open Liberty notices a lost connection only when a call fails. */
    @Test
    void shouldWorkAgainAfterTheDatabaseEndsTheConnections() throws Exception {
        assertEquals("Ada", call("order"));

        endConnections();
        call("order");
        empty();

        assertEquals("Ada", call("order"));
        assertEquals(new Stored(1, 1, 0), stored());
    }

    private String call(String scenario) throws IOException, InterruptedException {
        URI uri = URI.create(
            "http://%s:%d/shop/api/%s".formatted(server.getHost(), server.getMappedPort(HTTP), scenario)
        );
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();

        return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private Stored stored() throws SQLException {
        try (
            Connection connection = connect();
            Statement statement = connection.createStatement();
            ResultSet row = statement.executeQuery(
                "SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM orders), (SELECT count(*) FROM notes)"
            )
        ) {
            row.next();

            return new Stored(row.getLong(1), row.getLong(2), row.getLong(3));
        }
    }

    /** Waits for each connection to end, so that no call still finds one open. */
    private void endConnections() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(
                "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity"
                    + " WHERE backend_type = 'client backend' AND pid <> pg_backend_pid()"
            );
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    /** The JAR of the driver this test itself uses. */
    private static Path driver() {
        return Path.of(
            URI.create(org.postgresql.Driver.class.getProtectionDomain().getCodeSource().getLocation().toString())
        );
    }
}
