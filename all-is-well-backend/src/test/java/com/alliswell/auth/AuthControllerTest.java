package com.alliswell.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AuthControllerTest {
    private static final String EMAIL = "demo@example.com";
    private static final String SIGNUP = """
            {"name":"Demo","email":" Demo@Example.com ","password":"test-only-123"}
            """;
    private static final String LOGIN = """
            {"email":"demo@example.com","password":"test-only-123"}
            """;

    @TempDir
    Path directory;

    private JdbcTemplate jdbc;
    private Accounts accounts;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        jdbc = SqliteAuthFixture.create(directory.resolve("app.db"));
        accounts = new Accounts(jdbc);
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(accounts)).build();
    }

    @Test
    void signupPersistsCredentialsAndLoginCreatesANewSession() throws Exception {
        MockHttpSession first = (MockHttpSession) mvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON).content(SIGNUP))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value(EMAIL))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andReturn().getRequest().getSession(false);
        assertThat(first).isNotNull();
        String owner = AccountSession.requireOwner(first);
        assertThat(jdbc.queryForObject("""
                SELECT u.password_hash FROM users u JOIN account_runtime r ON r.user_id = u.id WHERE r.owner_id = ?
                """, String.class, owner))
                .matches("pbkdf2\\$[0-9a-f]{32}\\$[0-9a-f]{64}");

        mvc.perform(post("/api/auth/login").session(first)
                        .contentType(MediaType.APPLICATION_JSON).content(LOGIN.replace("test-only-123", "invalid")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        MockHttpSession second = (MockHttpSession) mvc.perform(post("/api/auth/login").session(first)
                        .contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                .andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);
        assertThat(first.isInvalid()).isTrue();
        assertThat(second).isNotNull();
        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThat(AccountSession.requireOwner(second)).isEqualTo(owner);

        mvc.perform(get("/api/auth/me").session(second))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Demo"))
                .andExpect(jsonPath("$.id").doesNotExist());
        mvc.perform(post("/api/auth/logout").session(second)).andExpect(status().isNoContent());
        assertThat(second.isInvalid()).isTrue();
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/logout")).andExpect(status().isNoContent());
    }

    @Test
    void acceptsExistingTeammateScryptPasswordAndPreservesTheMappedOwner() throws Exception {
        String hash = "scrypt$00112233445566778899aabbccddeeff$"
                + "62e7a263a1ec0bb0fd12ef9ab7ee3a06673869619b9d6299c89b4cd29c3282ad1c"
                + "585febb775cf5555e9785d541f16f8b704241499200aff1e4d91f015afc56c";
        jdbc.update("INSERT INTO users (email, name, password_hash, created_at) VALUES (?, ?, ?, ?)",
                EMAIL, "Teammate member", hash, "2026-11-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO account_runtime (user_id, owner_id)
                SELECT id, 'preserved-owner' FROM users WHERE email = ?
                """, EMAIL);

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN.replace("test-only-123", "incorrect-pass")))
                .andExpect(status().isUnauthorized());
        MockHttpSession session = (MockHttpSession) mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Teammate member"))
                .andReturn().getRequest().getSession(false);
        assertThat(AccountSession.requireOwner(session)).isEqualTo("preserved-owner");
    }

    @Test
    void configuredAdminUsesNormalLoginAndPasswordChangeInvalidatesOldSession() throws Exception {
        accounts.configureAdmin("office-admin", "test-only-123");
        MockHttpSession login = (MockHttpSession) mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN.replace(EMAIL, "office-admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("admin"))
                .andReturn().getRequest().getSession(false);
        assertThat(login).isNotNull();

        accounts.configureAdmin("office-admin", "new-test-only-123");
        mvc.perform(get("/api/auth/me").session(login)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN.replace(EMAIL, "office-admin")))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN.replace(EMAIL, "office-admin").replace("test-only-123", "new-test-only-123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("admin"));
    }

    @Test
    void signupRejectsDuplicateNormalizedEmail() throws Exception {
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(SIGNUP))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(SIGNUP.replace(" Demo@Example.com ", EMAIL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACCOUNT_EXISTS"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isEqualTo(1);
    }

    @Test
    void boundsAuthAttemptsFromTheSameClient() throws Exception {
        for (int index = 0; index < 10; index++) {
            mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("AUTH_RATE_LIMITED"));
    }
}
