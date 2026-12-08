package com.officechat.office_chat_backend;

import com.jayway.jsonpath.JsonPath;
import com.officechat.office_chat_backend.user.Role;
import com.officechat.office_chat_backend.user.User;
import com.officechat.office_chat_backend.user.UserRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Real app, real HTTP layer (MockMvc), real PostgreSQL - in its own database "office_chat_test", built by the
 * Flyway migrations, so the developer's office_chat data is never touched. Each test makes its own users
 * (random emails), so runs don't depend on each other. Skipped on machines without the local PostgreSQL.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class IntegrationTestBase {

    private static final String TEST_DB = "office_chat_test";

    @Autowired protected MockMvc mvc;
    @Autowired protected UserRepository users;
    @Autowired protected PasswordEncoder passwordEncoder;

    private static Properties secrets() {
        Path file = Path.of("local-secrets.properties");
        Properties p = new Properties();
        if (!Files.exists(file)) return p;
        try (InputStream in = Files.newInputStream(file)) { p.load(in); } catch (Exception ignored) { }
        return p;
    }

    @BeforeAll
    static void needsLocalDatabase() {
        Assumptions.assumeTrue(secrets().getProperty("PGPASSWORD") != null, "no local PostgreSQL configured");
    }

    @DynamicPropertySource
    static void testDatabase(DynamicPropertyRegistry registry) throws Exception {
        String password = secrets().getProperty("PGPASSWORD");
        if (password == null) return;
        try (Connection c = DriverManager.getConnection("jdbc:postgresql://localhost:5432/postgres", "postgres", password);
             var exists = c.prepareStatement("select 1 from pg_database where datname = ?")) {
            exists.setString(1, TEST_DB);
            if (!exists.executeQuery().next()) {
                try (var st = c.createStatement()) { st.execute("create database " + TEST_DB); }
            }
        }
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://localhost:5432/" + TEST_DB);
    }

    /** A new active user with this password. */
    protected User newUser(String name, String password, Role role) {
        return users.save(User.builder()
                .name(name)
                .email(name.toLowerCase().replace(' ', '.') + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local")
                .password(passwordEncoder.encode(password))
                .role(role)
                .active(true)
                .build());
    }

    /** Signs in through the real /api/auth/login and returns the bearer token. */
    protected String login(User u, String password) throws Exception {
        String body = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + u.getEmail() + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }

    protected ResultActions postJson(String url, String token, String json) throws Exception {
        var req = post(url).contentType(MediaType.APPLICATION_JSON).content(json);
        if (token != null) req.header("Authorization", "Bearer " + token);
        return mvc.perform(req);
    }

    protected ResultActions getAs(String url, String token) throws Exception {
        var req = get(url);
        if (token != null) req.header("Authorization", "Bearer " + token);
        return mvc.perform(req);
    }

    protected static <T> T json(ResultActions r, String path) throws Exception {
        return JsonPath.read(r.andReturn().getResponse().getContentAsString(), path);
    }
}
