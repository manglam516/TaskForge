package com.taskforge;

import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


@Testcontainers
public abstract class PostgresTest {
    static final String PASSWORD = java.util.UUID.randomUUID().toString();
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12");

    protected static ConfigurableApplicationContext application;

    @BeforeAll
    protected static void start() {
        startRole("API");
    }

    protected static void startRole(String role, String... args) {
        application = new SpringApplicationBuilder(TaskForgeApplication.class)
                .profiles("test")
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("container", Map.of(
                                "server.port", 0,
                                "taskforge.role", role,
                                "TASKFORGE_JWT_SECRET", java.util.Base64.getEncoder().encodeToString(
                                        new java.security.SecureRandom().generateSeed(32)),
                                "TASKFORGE_ADMIN_EMAIL", "admin@example.org",
                                "TASKFORGE_ADMIN_PASSWORD", PASSWORD,
                                "taskforge.quota.user", "2",
                                "taskforge.quota.system", "3",
                                "spring.datasource.url", postgres.getJdbcUrl(),
                                "spring.datasource.username", postgres.getUsername(),
                                "spring.datasource.password", postgres.getPassword()))))
                .run(args);
    }

    @AfterAll
    protected static void stop() {
        if (application != null) {
            application.close();
        }
    }

}
