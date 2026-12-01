package com.alliswell.auth;

import java.nio.file.Path;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

final class SqliteAuthFixture {
    private SqliteAuthFixture() {
    }

    static String url(Path file) {
        return "jdbc:sqlite:" + file.toAbsolutePath().toString().replace('\\', '/')
                + "?foreign_keys=on&transaction_mode=IMMEDIATE&busy_timeout=5000";
    }

    static JdbcTemplate create(Path file) {
        DriverManagerDataSource source = new DriverManagerDataSource(url(file));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        return new JdbcTemplate(source);
    }
}
