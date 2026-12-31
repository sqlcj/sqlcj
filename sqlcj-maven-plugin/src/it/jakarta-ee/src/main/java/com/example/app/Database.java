package com.example.app;

import jakarta.annotation.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;

import javax.sql.DataSource;

@ApplicationScoped
public class Database {
    @Produces
    @Resource(lookup = "java:comp/DefaultDataSource")
    private DataSource dataSource;
}
