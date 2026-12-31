package com.example.app;

import org.testcontainers.images.builder.ImageFromDockerfile;

import java.nio.file.Path;

class WildFlyTest extends ServerTest {

    WildFlyTest() {
        super(
            new ImageFromDockerfile()
                .withFileFromPath("wildfly.cli", Path.of("servers/wildfly.cli"))
                .withDockerfileFromBuilder(
                    builder -> builder.from("quay.io/wildfly/wildfly:42.0.1.Final-jdk21")
                        .copy("postgresql.jar", "/tmp/postgresql.jar")
                        .copy("wildfly.cli", "/tmp/wildfly.cli")
                        .run("/opt/jboss/wildfly/bin/jboss-cli.sh --file=/tmp/wildfly.cli")
                ),
            "/opt/jboss/wildfly/standalone/deployments"
        );
    }
}
