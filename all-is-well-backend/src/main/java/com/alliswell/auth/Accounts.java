package com.alliswell.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.bouncycastle.crypto.generators.SCrypt;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class Accounts {
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s.]+(?:\\.[^@\\s.]+)+");
    private static final int SALT_BYTES = 16;
    private static final Pattern ADMIN_ID = Pattern.compile("[a-z0-9_.-]{1,80}");
    private static final int HASH_BYTES = 32;
    private static final int HASH_ITERATIONS = 600_000;
    private static final HexFormat HEX = HexFormat.of();
    private static final String ACCOUNT_COLUMNS = "r.owner_id, u.email, u.name, u.role, r.session_version";

    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    Accounts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    AccountSession.Account signup(String rawName, String rawEmail, String password) {
        String name = rawName == null ? "" : rawName.strip();
        if (name.isEmpty() || name.length() > 80) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이름을 1~80자로 입력해 주세요.");
        }
        String email = email(rawEmail);
        validatePassword(password);

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        insert(email, name, password, id, "user", false, now, now);
        return new AccountSession.Account(id, name, email, "user", 0);
    }

    AccountSession.Account login(String rawEmail, String password) {
        String email = loginId(rawEmail);
        validatePassword(password);
        Credentials credentials = credentials(email);

        if (credentials == null) {
            passwordHash(password, new byte[SALT_BYTES]);
            throw invalidCredentials();
        }
        if (!matches(password, credentials.passwordHash())
                || !"active".equals(credentials.status()) || credentials.deleted()) {
            throw invalidCredentials();
        }
        AccountSession.Account account = credentials.account();
        if (jdbc.update("""
                UPDATE users SET last_login_at = ?
                WHERE id = ? AND status = 'active' AND EXISTS (
                    SELECT 1 FROM account_runtime WHERE user_id = users.id AND session_version = ? AND deleted = 0
                )
                """, Instant.now().toString(), credentials.userId(), account.sessionVersion()) == 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요.");
        }
        return account;
    }

    AccountSession.Account requireCurrentAccount(AccountSession.Account session) {
        return jdbc.query("SELECT " + ACCOUNT_COLUMNS + """
                 FROM users u JOIN account_runtime r ON r.user_id = u.id
                WHERE r.owner_id = ? AND u.status = 'active' AND r.session_version = ? AND r.deleted = 0
                """, (row, rowNumber) -> readAccount(row), session.id(), session.sessionVersion())
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요."));
    }

    @Transactional
    void configureAdmin(String rawId, String password) {
        if (rawId.isBlank() && password.isEmpty()) {
            suspendManagedAdmins(null);
            return;
        }
        String id;
        try {
            id = loginId(rawId);
            validatePassword(password);
        } catch (ResponseStatusException error) {
            throw new IllegalStateException("ADMIN_ID와 ADMIN_PASSWORD 설정을 확인해 주세요.");
        }
        Credentials existing = credentials(id);
        if (existing != null && (existing.deleted() || !"admin".equals(existing.account().role()))) {
            throw new IllegalStateException("ADMIN_ID는 기존 일반 회원과 다른 값으로 설정해 주세요.");
        }
        suspendManagedAdmins(id);
        if (existing == null) {
            insert(id, "관리자", password, UUID.randomUUID().toString(), "admin", true,
                    Instant.now().toString(), null);
            return;
        }
        if ("active".equals(existing.status()) && matches(password, existing.passwordHash())) {
            jdbc.update("UPDATE account_runtime SET managed_admin = 1 WHERE user_id = ?", existing.userId());
        } else {
            jdbc.update("""
                    UPDATE users SET password_hash = ?, status = 'active' WHERE id = ?
                    """, encodePassword(password), existing.userId());
            jdbc.update("""
                    UPDATE account_runtime SET managed_admin = 1, session_version = session_version + 1
                    WHERE user_id = ?
                    """, existing.userId());
        }
    }

    private void insert(String email, String name, String password, String owner, String role,
            boolean managedAdmin, String createdAt, String lastLoginAt) {
        int inserted = jdbc.update("""
                INSERT INTO users (email, name, password_hash, role, created_at, last_login_at)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(email) DO NOTHING
                """, email, name, encodePassword(password), role, createdAt, lastLoginAt);
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 가입된 이메일이에요.");
        }
        jdbc.update("""
                INSERT INTO account_runtime (user_id, owner_id, managed_admin)
                SELECT id, ?, ? FROM users WHERE email = ?
                """, owner, managedAdmin ? 1 : 0, email);
    }

    private void suspendManagedAdmins(String except) {
        jdbc.update("""
                UPDATE account_runtime SET session_version = session_version + 1
                WHERE managed_admin = 1 AND deleted = 0 AND user_id IN (
                    SELECT id FROM users WHERE status = 'active' AND (? IS NULL OR email <> ?)
                )
                """, except, except);
        jdbc.update("""
                UPDATE users SET status = 'suspended'
                WHERE status = 'active' AND (? IS NULL OR email <> ?) AND id IN (
                    SELECT user_id FROM account_runtime WHERE managed_admin = 1 AND deleted = 0
                )
                """, except, except);
    }

    private Credentials credentials(String email) {
        return jdbc.query("SELECT " + ACCOUNT_COLUMNS + """
                , u.id AS user_id, u.status, u.password_hash, r.deleted
                FROM users u JOIN account_runtime r ON r.user_id = u.id WHERE u.email = ?
                """, (row, rowNumber) -> new Credentials(
                        readAccount(row), row.getLong("user_id"), row.getString("status"),
                        row.getString("password_hash"), row.getBoolean("deleted")), email)
                .stream()
                .findFirst()
                .orElse(null);
    }

    private static AccountSession.Account readAccount(ResultSet row) throws SQLException {
        return new AccountSession.Account(row.getString("owner_id"), row.getString("name"),
                row.getString("email"), row.getString("role"), row.getLong("session_version"));
    }

    private static ResponseStatusException invalidCredentials() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않아요.");
    }

    private String encodePassword(String password) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        return "pbkdf2$" + HEX.formatHex(salt) + "$" + HEX.formatHex(passwordHash(password, salt));
    }

    private static boolean matches(String password, String hash) {
        String[] fields = hash.split("\\$", -1);
        if (fields.length != 3 || fields[1].length() != SALT_BYTES * 2) {
            return false;
        }
        try {
            byte[] salt = HEX.parseHex(fields[1]);
            byte[] expected = HEX.parseHex(fields[2]);
            return switch (fields[0]) {
                case "pbkdf2" -> expected.length == HASH_BYTES
                        && MessageDigest.isEqual(expected, passwordHash(password, salt));
                case "scrypt" -> expected.length == 64 && MessageDigest.isEqual(expected,
                        SCrypt.generate(password.getBytes(StandardCharsets.UTF_8), salt, 16_384, 8, 1, 64));
                default -> false;
            };
        } catch (IllegalArgumentException invalidHash) {
            return false;
        }
    }

    private static String loginId(String value) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return ADMIN_ID.matcher(normalized).matches() ? normalized : email(normalized);
    }

    private static String email(String value) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (normalized.length() > 254 || !EMAIL.matcher(normalized).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이메일 형식을 확인해 주세요.");
        }
        return normalized;
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < 6 || password.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "비밀번호를 6~128자로 입력해 주세요.");
        }
    }

    private static byte[] passwordHash(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, HASH_ITERATIONS, HASH_BYTES * Byte.SIZE);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("비밀번호 해시를 생성할 수 없어요.", error);
        } finally {
            spec.clearPassword();
        }
    }

    private record Credentials(AccountSession.Account account, long userId, String status, String passwordHash,
            boolean deleted) {
    }
}
