package com.example.app;

import com.example.app.db.repositories.UserRepository;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;

public class App {
    public static void main(String[] args) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(args[0]);
        UserRepository userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
        System.out.println(userRepository.findUserByEmail("ada@example.com")
            .orElseGet(() -> userRepository.createUser("Ada Lovelace", "ada@example.com")));
    }
}
