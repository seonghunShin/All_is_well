package com.alliswell.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AdminControllerTest {
    @TempDir
    Path directory;

    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        jdbc = SqliteAuthFixture.create(directory.resolve("app.db"));
        Accounts accounts = new Accounts(jdbc);
        mvc = MockMvcBuilders.standaloneSetup(new AdminController(new AdminMembers(accounts, jdbc))).build();
        insert("root", "Configured Admin", "admin", "active", true);
        insert("staff", "Staff", "admin", "active", false);
        insert("regular", "100% Member", "user", "active", false);
    }

    @Test
    void requiresAuthenticatedAdministratorForReadsAndWrites() throws Exception {
        mvc.perform(get("/api/admin/stats"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users").session(session("regular")))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/users/staff").session(session("regular"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"user\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/admin/users/staff"))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE email = 'staff@example.com'", String.class))
                .isEqualTo("admin");
    }

    @Test
    void listsOnlyVisibleMembersAndTreatsSearchWildcardsAsLiteral() throws Exception {
        insert("other", "100 More Members", "user", "suspended", false);
        insert("removed", "100% Removed", "user", "deleted", false);
        insert("legacy", "Legacy", "user", "active", false);
        jdbc.update("UPDATE users SET created_at = ? WHERE email = 'staff@example.com'",
                Instant.now().minus(8, ChronoUnit.DAYS).toString());
        jdbc.update("UPDATE users SET created_at = '' WHERE email = 'legacy@example.com'");
        MockHttpSession admin = session("root");

        mvc.perform(get("/api/admin/stats").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(5))
                .andExpect(jsonPath("$.newLast7d").value(3))
                .andExpect(jsonPath("$.admins").value(2))
                .andExpect(jsonPath("$.suspended").value(1));
        mvc.perform(get("/api/admin/users").param("q", "100%").param("pageSize", "1").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.pageSize").value(1))
                .andExpect(jsonPath("$.users[0].id").value("regular"))
                .andExpect(jsonPath("$.users[0].name").value("100% Member"))
                .andExpect(jsonPath("$.users[0].createdAt").isString())
                .andExpect(jsonPath("$.users[0].passwordHash").doesNotExist());
        mvc.perform(get("/api/admin/users").param("page", "0").session(admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/users").param("page", "5").param("pageSize", "1").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users[0].id").value("legacy"));
    }

    @Test
    void protectConfiguredAndCurrentAdminsAndRevokeChangedSessions() throws Exception {
        MockHttpSession staff = session("staff");
        MockHttpSession admin = session("root");
        mvc.perform(patch("/api/admin/users/staff").session(staff)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"user\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/admin/users/root").session(staff))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/admin/users/staff").session(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"suspended\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.status").value("suspended"));
        mvc.perform(get("/api/admin/stats").session(staff)).andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/admin/users/staff").session(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"active\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/admin/stats").session(staff)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/stats").session(session("staff"))).andExpect(status().isOk());
    }

    @Test
    void softDeletionRevokesAccessAndRetainsIdForBookingOwnership() throws Exception {
        MockHttpSession admin = session("root");
        MockHttpSession staff = session("staff");
        mvc.perform(delete("/api/admin/users/staff").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        assertThat(jdbc.queryForMap("""
                SELECT r.owner_id, u.status, u.role, r.deleted
                FROM users u JOIN account_runtime r ON r.user_id = u.id WHERE r.owner_id = 'staff'
                """))
                .containsEntry("owner_id", "staff")
                .containsEntry("status", "suspended")
                .containsEntry("role", "user")
                .containsEntry("deleted", 1);
        mvc.perform(get("/api/admin/stats").session(staff)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users").param("q", "staff").session(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(patch("/api/admin/users/staff").session(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"active\"}"))
                .andExpect(status().isNotFound());
    }

    private void insert(String id, String name, String role, String status, boolean managed) {
        String email = id + "@example.com";
        jdbc.update("""
                INSERT INTO users (email, name, password_hash, role, status, created_at)
                VALUES (?, ?, 'test-placeholder', ?, ?, ?)
                """, email, name, role, status.equals("deleted") ? "suspended" : status, Instant.now().toString());
        jdbc.update("""
                INSERT INTO account_runtime (user_id, owner_id, managed_admin, deleted)
                SELECT id, ?, ?, ? FROM users WHERE email = ?
                """, id, managed ? 1 : 0, status.equals("deleted") ? 1 : 0, email);
    }

    private MockHttpSession session(String id) {
        AccountSession.Account account = jdbc.queryForObject("""
                SELECT r.owner_id, u.email, u.name, u.role, r.session_version
                FROM users u JOIN account_runtime r ON r.user_id = u.id WHERE r.owner_id = ?
                """, (row, number) -> new AccountSession.Account(row.getString("owner_id"), row.getString("name"),
                        row.getString("email"), row.getString("role"), row.getLong("session_version")), id);
        MockHttpServletRequest request = new MockHttpServletRequest();
        AccountSession.start(request, account);
        return (MockHttpSession) request.getSession(false);
    }
}
