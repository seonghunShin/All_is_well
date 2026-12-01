package com.alliswell.booking;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Order(-100)
class LegacyH2Importer implements ApplicationRunner {
    private static final String MIGRATION = "spring-h2-to-teammate-sqlite-v1";
    private static final String EXTENSION = ".mv.db";
    private final JdbcTemplate sqlite;
    private final String legacyFile;

    LegacyH2Importer(JdbcTemplate sqlite, @Value("${booking.legacy-h2-file:}") String legacyFile) {
        this.sqlite = sqlite;
        this.legacyFile = legacyFile;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (legacyFile.isBlank()) {
            return;
        }
        Path source = Path.of(legacyFile).toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) {
            return;
        }
        if (sqlite.update("INSERT INTO data_migrations (name) VALUES (?) ON CONFLICT(name) DO NOTHING",
                MIGRATION) == 0) {
            return;
        }
        String filename = source.toString().replace('\\', '/');
        if (!filename.endsWith(EXTENSION) || filename.contains(";")) {
            throw new IllegalStateException("이전 H2 경로를 .mv.db 파일로 지정해 주세요.");
        }
        String url = "jdbc:h2:file:" + filename.substring(0, filename.length() - EXTENSION.length())
                + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r";
        try (Connection legacy = DriverManager.getConnection(url, "sa", "")) {
            if (hasTable(legacy, "ACCOUNTS")) {
                importAccounts(legacy);
            }
            if (hasTable(legacy, "BOOKING_STATE")) {
                importBookings(legacy);
            }
        } catch (SQLException error) {
            throw new IllegalStateException("이전 H2 데이터를 읽을 수 없어요. 기존 서버를 종료한 뒤 다시 시도해 주세요.", error);
        }
    }

    private void importAccounts(Connection legacy) throws SQLException {
        try (var query = legacy.createStatement(); var rows = query.executeQuery("SELECT * FROM accounts")) {
            Set<String> columns = new HashSet<>();
            var metadata = rows.getMetaData();
            for (int index = 1; index <= metadata.getColumnCount(); index++) {
                columns.add(metadata.getColumnLabel(index).toLowerCase(Locale.ROOT));
            }
            while (rows.next()) {
                importAccount(rows, columns);
            }
        }
    }

    private void importAccount(ResultSet row, Set<String> columns) throws SQLException {
        String owner = row.getString("id");
        String email = row.getString("email");
        HexFormat hex = HexFormat.of();
        String hash = "pbkdf2$" + hex.formatHex(row.getBytes("password_salt"))
                + "$" + hex.formatHex(row.getBytes("password_hash"));
        String role = columns.contains("role") && "admin".equals(row.getString("role")) ? "admin" : "user";
        String oldStatus = columns.contains("status") ? row.getString("status") : "active";
        String status = "active".equals(oldStatus) ? "active" : "suspended";
        boolean managed = columns.contains("managed_admin") && row.getBoolean("managed_admin");
        int inserted = sqlite.update("""
                INSERT INTO users (email, name, password_hash, role, status, created_at, last_login_at)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(email) DO NOTHING
                """, email, row.getString("display_name"), hash, role, status,
                timestamp(row, columns, "created_at", ""), timestamp(row, columns, "last_login_at", null));
        Long userId = sqlite.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        if (inserted == 1) {
            sqlite.update("""
                    INSERT INTO account_runtime (user_id, owner_id, managed_admin, deleted) VALUES (?, ?, ?, ?)
                    """, userId, owner, managed ? 1 : 0, "deleted".equals(oldStatus) ? 1 : 0);
        } else if (sqlite.update("""
                UPDATE account_runtime SET owner_id = ?
                WHERE user_id = ? AND (owner_id = CAST(user_id AS TEXT) OR owner_id = ?)
                """, owner, userId, owner) == 0) {
            throw new IllegalStateException("이전 예약과 회원을 자동으로 연결할 수 없어요.");
        }
    }

    private void importBookings(Connection legacy) throws SQLException {
        try (var query = legacy.createStatement();
             var rows = query.executeQuery("SELECT revision, state_json FROM booking_state WHERE id = 1")) {
            if (rows.next() && rows.getLong("revision") > 0 && sqlite.update("""
                    INSERT INTO booking_state (id, revision, state_json) VALUES (1, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET revision = excluded.revision, state_json = excluded.state_json
                    WHERE booking_state.revision = 0
                    """, rows.getLong("revision"), rows.getString("state_json")) == 0) {
                throw new IllegalStateException("새 SQLite와 이전 H2에 예약 상태가 모두 있어 자동으로 합칠 수 없어요.");
            }
        }
    }

    private static boolean hasTable(Connection source, String name) throws SQLException {
        try (var query = source.prepareStatement("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = ?
                """)) {
            query.setString(1, name);
            try (var result = query.executeQuery()) {
                return result.next() && result.getInt(1) > 0;
            }
        }
    }

    private static String timestamp(ResultSet row, Set<String> columns, String name, String fallback)
            throws SQLException {
        if (!columns.contains(name)) {
            return fallback;
        }
        OffsetDateTime value = row.getObject(name, OffsetDateTime.class);
        return value == null ? fallback : value.toInstant().toString();
    }
}
