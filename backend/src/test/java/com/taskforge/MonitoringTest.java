package com.taskforge;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.*;

class MonitoringTest extends PostgresTest {
    @Test
    void separateListenerAndDatabaseReconnectPreserveAcceptedIntent() throws Exception {
        stop();
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        startRole("API", "--spring.profiles.include=monitoring", "--management.server.port=" + port,
                "--spring.datasource.hikari.connection-timeout=1000");
        var db = application.getBean(JdbcTemplate.class);
        db.update("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT id,'DEMO_TASK','NORMAL','QUEUED','{"durationMs":0}',now(),3,30 FROM users
                """);
        try (var client = HttpClient.newHttpClient()) {
            int publicPort = application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
            assertThat(scrape(client, publicPort).statusCode()).isIn(401, 403, 404);
            var response = scrape(client, port);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("jvm_memory_used_bytes", "role=\"API\"")
                    .doesNotContain(PASSWORD, "admin@example.org", "durationMs", "jobId=", "userId=", "eventId=");
        }
        // Block new sessions and cut existing connections on this disposable database only.
        String maintenance = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/postgres";
        try (var control = DriverManager.getConnection(maintenance, postgres.getUsername(), postgres.getPassword());
             var statement = control.createStatement()) {
            statement.execute("ALTER DATABASE " + postgres.getDatabaseName() + " ALLOW_CONNECTIONS false");
            try {
                statement.execute("SELECT pg_terminate_backend(pid, 2000) FROM pg_stat_activity "
                        + "WHERE datname='" + postgres.getDatabaseName() + "'  AND backend_type='client backend'");
                assertThatThrownBy(() -> db.queryForObject("SELECT 1", Integer.class)).isInstanceOf(DataAccessException.class);
            } finally {
                statement.execute("ALTER DATABASE " + postgres.getDatabaseName() + " ALLOW_CONNECTIONS true");
            }
        }
        assertThat(db.queryForObject("""
                SELECT count(*) FROM jobs JOIN outbox_events o ON o.job_id=jobs.id
                WHERE state='QUEUED' AND o.status='PENDING'
                """, Integer.class)).isOne();
    }

    private HttpResponse<String> scrape(HttpClient client, int port) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/prometheus"))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
}
