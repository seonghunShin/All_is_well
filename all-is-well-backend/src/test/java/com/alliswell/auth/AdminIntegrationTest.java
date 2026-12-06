package com.alliswell.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.alliswell.AllIsWellApplication;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.GenericWebApplicationContext;

class AdminIntegrationTest {
    @TempDir
    Path directory;

    @Test
    void startupCreatesAdminAndSuspensionRevokesAnExistingBookingSession() throws Exception {
        try (ConfigurableApplicationContext application = new SpringApplicationBuilder(AllIsWellApplication.class)
                .contextFactory(type -> {
                    GenericWebApplicationContext context = new GenericWebApplicationContext();
                    context.setServletContext(new MockServletContext());
                    return context;
                })
                .run("--spring.datasource.url=" + SqliteAuthFixture.url(directory.resolve("app.db")),
                        "--booking.legacy-h2-file=",
                        "--ADMIN_ID=integration-admin", "--ADMIN_PASSWORD=test-only-admin",
                        "--booking.log-file=target/admin-integration-events.jsonl")) {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) application)
                    .addFilters(application.getBean(BrowserSessionFilter.class))
                    .build();
            verifyAdminFlow(mvc, application.getBean(JdbcTemplate.class));
        }
    }

    private static void verifyAdminFlow(MockMvc mvc, JdbcTemplate jdbc) throws Exception {
        MockHttpSession admin = (MockHttpSession) mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"integration-admin","password":"test-only-admin"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("admin"))
                .andReturn().getRequest().getSession(false);
        MockHttpSession member = (MockHttpSession) mvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Booking member","email":"booking-member@example.com","password":"test-only-user"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("user"))
                .andReturn().getRequest().getSession(false);
        mvc.perform(post("/api/bookings/holds/sample/confirm")
                        .servletPath("/api/bookings/holds/sample/confirm").session(member))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));
        String memberId = jdbc.queryForObject("""
                SELECT r.owner_id FROM users u JOIN account_runtime r ON r.user_id = u.id WHERE u.email = ?
                """,
                String.class, "booking-member@example.com");

        mvc.perform(get("/api/admin/stats").session(member)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/stats").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));
        mvc.perform(patch("/api/admin/users/{id}", memberId)
                        .servletPath("/api/admin/users/" + memberId)
                        .session(admin)
                        .header("Origin", "https://other.example.com")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"suspended\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_MISMATCH"));
        mvc.perform(patch("/api/admin/users/{id}", memberId).session(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"suspended\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.status").value("suspended"));
        mvc.perform(get("/api/bookings").servletPath("/api/bookings").session(member))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}
