package com.taskforge;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class InfrastructureTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12");

    private static ConfigurableApplicationContext application;

    @BeforeAll
    static void start() {
        application = new SpringApplicationBuilder(TaskForgeApplication.class)
                .profiles("test")
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("container", Map.of(
                                "server.port", 0,
                                "spring.datasource.url", postgres.getJdbcUrl(),
                                "spring.datasource.username", postgres.getUsername(),
                                "spring.datasource.password", postgres.getPassword()))))
                .run();
    }

    @AfterAll
    static void stop() {
        if (application != null) {
            application.close();
        }
    }

    @Test
    void connectsToPostgres17WithOnlyFlywayMetadata() {
        var jdbc = application.getBean(JdbcTemplate.class);
        var flyway = application.getBean(Flyway.class);
        assertThat(jdbc.queryForObject("show server_version", String.class)).startsWith("17.");
        assertThat(jdbc.queryForList(
                "select tablename from pg_tables where schemaname = 'public'", String.class))
                .containsExactly("flyway_schema_history");
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().applied()).isEmpty();
        assertThat(application.getBean(EntityManagerFactory.class).getProperties())
                .containsEntry("hibernate.hbm2ddl.auto", "validate");
    }

    @Test
    void exposesOnlyAggregateHealth() throws Exception {
        int port = application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        URI base = URI.create("http://127.0.0.1:" + port + "/actuator");
        try (var client = HttpClient.newHttpClient()) {
            for (String path : new String[]{"/health", "", "/env", "/configprops", "/metrics", "/health/db", "/health/liveness", "/health/readiness"}) {
                var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5)).build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (path.equals("/health")) {
                    assertThat(response.statusCode()).isEqualTo(200);
                    assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
                } else {
                    assertThat(response.statusCode()).as(path).isEqualTo(404);
                }
            }
        }
    }
}
