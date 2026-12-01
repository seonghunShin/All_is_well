package com.alliswell.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class LegacyH2ImporterTest {
    @TempDir
    Path directory;

    @Test
    void importsReservationOwnersWithoutReplacingTeammateCredentials() throws Exception {
        String legacyDatabase = directory.resolve("legacy").toString().replace('\\', '/');
        String state = new ObjectMapper().writeValueAsString(new BookingState());
        try (var connection = DriverManager.getConnection("jdbc:h2:file:" + legacyDatabase, "sa", "");
             var schema = connection.createStatement()) {
            schema.execute("""
                    CREATE TABLE accounts (
                        id VARCHAR(36) PRIMARY KEY, email VARCHAR(254), display_name VARCHAR(80),
                        password_salt VARBINARY(16), password_hash VARBINARY(32)
                    )
                    """);
            schema.execute("CREATE TABLE booking_state (id INTEGER PRIMARY KEY, revision BIGINT, state_json CLOB)");
            try (var user = connection.prepareStatement("INSERT INTO accounts VALUES (?, ?, ?, ?, ?)");
                 var booking = connection.prepareStatement("INSERT INTO booking_state VALUES (1, 3, ?)")) {
                insertLegacyUser(user, "legacy-shared", "shared@example.test");
                insertLegacyUser(user, "legacy-only", "legacy@example.test");
                booking.setString(1, state);
                booking.executeUpdate();
            }
        }

        var destination = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("teammate.db"));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(destination);
        var jdbc = new JdbcTemplate(destination);
        jdbc.update("""
                INSERT INTO users (id, email, name, password_hash, created_at)
                VALUES (1, 'shared@example.test', 'Teammate member', 'teammate-fixture', '')
                """);
        jdbc.update("INSERT INTO account_runtime (user_id, owner_id) VALUES (1, '1')");
        var importer = new LegacyH2Importer(jdbc, legacyDatabase + ".mv.db");
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(destination));
        transaction.executeWithoutResult(status -> importer.run(null));
        transaction.executeWithoutResult(status -> importer.run(null));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT password_hash FROM users WHERE id = 1", String.class))
                .isEqualTo("teammate-fixture");
        assertThat(jdbc.queryForList("SELECT owner_id FROM account_runtime ORDER BY user_id", String.class))
                .containsExactly("legacy-shared", "legacy-only");
        assertThat(jdbc.queryForObject("SELECT state_json FROM booking_state WHERE id = 1", String.class))
                .isEqualTo(state);
        assertThat(jdbc.queryForObject("SELECT revision FROM booking_state WHERE id = 1", Long.class))
                .isEqualTo(3L);
    }

    private static void insertLegacyUser(PreparedStatement insert, String id, String email) throws SQLException {
        insert.setString(1, id);
        insert.setString(2, email);
        insert.setString(3, "Legacy member");
        insert.setBytes(4, new byte[16]);
        insert.setBytes(5, new byte[32]);
        insert.executeUpdate();
    }
}
