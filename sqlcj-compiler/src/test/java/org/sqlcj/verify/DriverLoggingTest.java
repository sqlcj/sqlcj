package org.sqlcj.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Proves that verifications that overlap in one JVM, as the goals of a
 * parallel Maven build do, leave the driver's logger as they found it.
 */
class DriverLoggingTest {

    private static final Logger DRIVER_LOGGER = Logger.getLogger("org.postgresql");

    /**
     * Two class loaders verify at once, each over a server that accepts the
     * connection and answers nothing until the test closes it. The second one
     * reaches its server only after the first one has restored the level.
     */
    @Test
    @Timeout(60)
    void shouldRestoreTheLevelWhenVerificationsOfTwoClassLoadersOverlap() throws Exception {
        Level original = DRIVER_LOGGER.getLevel();

        DRIVER_LOGGER.setLevel(Level.INFO);

        try (
            ServerSocket firstServer = server();
            ServerSocket secondServer = server();
            URLClassLoader firstLoader = loader();
            URLClassLoader secondLoader = loader()
        ) {
            assertNotSame(
                firstLoader.loadClass(DatabaseConnection.class.getName()),
                secondLoader.loadClass(DatabaseConnection.class.getName())
            );

            Thread first = verification(firstLoader, firstServer);
            Thread second;

            first.start();

            try (Socket connection = firstServer.accept()) {
                assertEquals(Level.OFF, DRIVER_LOGGER.getLevel());

                second = verification(secondLoader, secondServer);
                second.start();

                secondServer.setSoTimeout(1000);
                assertThrows(SocketTimeoutException.class, secondServer::accept);

                firstServer.close();
            }

            first.join();
            secondServer.setSoTimeout(0);

            try (Socket connection = secondServer.accept()) {
                assertEquals(Level.OFF, DRIVER_LOGGER.getLevel());

                secondServer.close();
            }

            second.join();

            assertEquals(Level.INFO, DRIVER_LOGGER.getLevel());
        } finally {
            DRIVER_LOGGER.setLevel(original);
        }
    }

    private static ServerSocket server() throws IOException {
        return new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    }

    /** A class loader that holds sqlcj and the driver for itself. */
    private static URLClassLoader loader() throws IOException {
        String[] entries = System.getProperty("java.class.path").split(File.pathSeparator);
        URL[] urls = new URL[entries.length];

        for (int index = 0; index < entries.length; index++) {
            urls[index] = Path.of(entries[index]).toUri().toURL();
        }

        return new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
    }

    /** A verification of the loader's own classes, which fails when the server closes. */
    private static Thread verification(ClassLoader loader, ServerSocket server) throws Exception {
        Class<?> settingsClass = loader.loadClass(ConnectionSettings.class.getName());
        Object verifier = loader.loadClass(QueryVerifier.class.getName()).getConstructor().newInstance();
        Object settings = settingsClass
            .getConstructor(String.class, String.class, String.class)
            .newInstance(
                "jdbc:postgresql://%s:%d/app?sslmode=disable&gssEncMode=disable"
                    .formatted(server.getInetAddress().getHostAddress(), server.getLocalPort()),
                "user",
                null
            );

        return new Thread(() -> {
            try {
                verifier.getClass()
                    .getMethod("verify", List.class, settingsClass)
                    .invoke(verifier, List.of(), settings);
            } catch (ReflectiveOperationException e) {
                // The failed connection, which this test does not look at.
            }
        });
    }
}
