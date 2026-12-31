package com.example.app;

import org.testcontainers.images.builder.ImageFromDockerfile;

import java.nio.file.Path;

class OpenLibertyTest extends ServerTest {

    OpenLibertyTest() {
        super(
            new ImageFromDockerfile()
                .withFileFromPath("open-liberty.xml", Path.of("servers/open-liberty.xml"))
                .withDockerfileFromBuilder(
                    builder -> builder.from("open-liberty:26.0.0.9-kernel-slim-java17-openj9")
                        .copy("open-liberty.xml", "/config/server.xml")
                        .copy("postgresql.jar", "/config/postgresql.jar")
                        .run("features.sh")
                ),
            "/config/apps"
        );
    }
}
