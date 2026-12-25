package com.taskforge;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class InfrastructureTest extends PostgresTest {
    @Test
    void connectsToPostgres17WithMigratedSchema() {
        var jdbc = application.getBean(JdbcTemplate.class);
        var flyway = application.getBean(Flyway.class);
        assertThat(jdbc.queryForObject("show server_version", String.class)).startsWith("17.");
        assertThat(jdbc.queryForList(
                "select tablename from pg_tables where schemaname = 'public'", String.class))
                .containsExactlyInAnyOrder("flyway_schema_history", "users", "jobs", "job_capacity", "job_attempts", "job_results", "schedules", "schedule_events", "outbox_events", "workers");
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().applied()).hasSize(6);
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
