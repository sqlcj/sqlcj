package com.example.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A Spring Boot application that configures nothing of sqlcj's at all.
 *
 * <p>It depends on the sqlcj Spring Boot starter and the PostgreSQL driver, and
 * declares no {@code @Bean} for an executor or for a repository and no
 * {@code @Import}: the starter auto-configures one executor over the
 * application's {@code DataSource} and registers the generated repositories of
 * {@code com.example.app.db.repositories}, which sits under this
 * {@code @SpringBootApplication} package, as beans built from it.
 * {@link LibraryService} therefore receives both repositories by constructor
 * injection.
 *
 * <p>The data source itself is the only configuration, and the test supplies it
 * on the command line, so this project carries no properties file either.
 */
@SpringBootApplication
public class App {

    public static void main(String[] args) {
        SpringApplication.run(App.class, args);
    }
}
