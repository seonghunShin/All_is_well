package com.alliswell.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class AdminMembers {
    private static final String MEMBER_COLUMNS =
            "r.owner_id, u.name, u.email, u.role, u.status, u.created_at, u.last_login_at, r.managed_admin";
    private static final String VISIBLE = """
             FROM users u JOIN account_runtime r ON r.user_id = u.id WHERE r.deleted = 0
            """;
    private static final String VISIBLE_SEARCH = VISIBLE + """
            AND (LOWER(u.name) LIKE ? ESCAPE '!' OR LOWER(u.email) LIKE ? ESCAPE '!')
            """;

    private final Accounts accounts;
    private final JdbcTemplate jdbc;

    AdminMembers(Accounts accounts, JdbcTemplate jdbc) {
        this.accounts = accounts;
        this.jdbc = jdbc;
    }

    Stats stats(AccountSession.Account actor) {
        requireAdmin(actor);
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS total,
                       COUNT(CASE WHEN julianday(u.created_at) >= julianday(?) THEN 1 END) AS recent,
                       COUNT(CASE WHEN u.role = 'admin' THEN 1 END) AS admins,
                       COUNT(CASE WHEN u.status = 'suspended' THEN 1 END) AS suspended
                """ + VISIBLE, (row, number) -> new Stats(row.getLong("total"), row.getLong("recent"),
                        row.getLong("admins"), row.getLong("suspended")), Instant.now().minus(7, ChronoUnit.DAYS).toString());
    }

    MemberPage list(AccountSession.Account actor, String query, int page, int pageSize) {
        requireAdmin(actor);
        if (page < 1 || pageSize < 1 || pageSize > 100 || query.length() > 254) {
            throw badRequest("페이지 번호, 페이지 크기 또는 검색어를 확인해 주세요.");
        }
        String keyword = query.strip().toLowerCase(Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_");
        String pattern = "%" + keyword + "%";
        long total = jdbc.queryForObject("SELECT COUNT(*) " + VISIBLE_SEARCH, Long.class, pattern, pattern);
        List<Member> users = jdbc.query("SELECT " + MEMBER_COLUMNS + " " + VISIBLE_SEARCH
                        + " ORDER BY julianday(u.created_at) DESC NULLS LAST, u.id ASC LIMIT ? OFFSET ?",
                AdminMembers::member, pattern, pattern, pageSize, (long) (page - 1) * pageSize);
        return new MemberPage(users, total, page, pageSize);
    }

    @Transactional
    public Member update(AccountSession.Account actor, String id, String role, String status) {
        Member target = requireMutableTarget(actor, id);
        if (role == null && status == null) {
            throw badRequest("변경할 권한 또는 상태를 선택해 주세요.");
        }
        if (role != null && !role.equals("user") && !role.equals("admin")) {
            throw badRequest("회원 권한을 확인해 주세요.");
        }
        if (status != null && !status.equals("active") && !status.equals("suspended")) {
            throw badRequest("회원 상태를 확인해 주세요.");
        }

        String nextRole = role == null ? target.role() : role;
        String nextStatus = status == null ? target.status() : status;
        if (target.role().equals(nextRole) && target.status().equals(nextStatus)) {
            return target;
        }
        updateAccess(id, nextRole, nextStatus, false);
        return findMember(id);
    }

    @Transactional
    public void delete(AccountSession.Account actor, String id) {
        requireMutableTarget(actor, id);
        updateAccess(id, "user", "suspended", true);
    }

    private void requireAdmin(AccountSession.Account actor) {
        if (!"admin".equals(accounts.requireCurrentAccount(actor).role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "관리자 권한이 필요해요.");
        }
    }

    private Member requireMutableTarget(AccountSession.Account actor, String id) {
        requireAdmin(actor);
        if (actor.id().equals(id)) {
            throw badRequest("본인 계정은 변경하거나 삭제할 수 없어요.");
        }
        if (id.length() > 36) {
            throw memberNotFound();
        }
        Member target = findMember(id);
        if (target.managedAdmin()) {
            throw badRequest("서버 설정에서 관리하는 관리자 계정은 변경하거나 삭제할 수 없어요.");
        }
        return target;
    }

    private void updateAccess(String id, String role, String status, boolean deleted) {
        jdbc.update("""
                UPDATE users SET role = ?, status = ? WHERE id = (
                    SELECT user_id FROM account_runtime WHERE owner_id = ?
                )
                """, role, status, id);
        jdbc.update("""
                UPDATE account_runtime SET deleted = ?, session_version = session_version + 1 WHERE owner_id = ?
                """, deleted ? 1 : 0, id);
    }

    private Member findMember(String id) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + VISIBLE + " AND r.owner_id = ?",
                        AdminMembers::member, id)
                .stream().findFirst().orElseThrow(AdminMembers::memberNotFound);
    }

    private static Member member(ResultSet row, int number) throws SQLException {
        return new Member(row.getString("owner_id"), row.getString("name"), row.getString("email"),
                row.getString("role"), row.getString("status"), timestamp(row, "created_at"),
                timestamp(row, "last_login_at"), row.getBoolean("managed_admin"));
    }

    private static String timestamp(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        return value == null || value.isBlank() ? null : value;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException memberNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "회원을 찾을 수 없어요.");
    }

    record Stats(long total, long newLast7d, long admins, long suspended) {
    }

    record MemberPage(List<Member> users, long total, int page, int pageSize) {
    }

    record Member(String id, String name, String email, String role, String status, String createdAt,
                  String lastLoginAt, boolean managedAdmin) {
    }
}
