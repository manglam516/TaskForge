package com.taskforge;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.sql.DriverManager;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiTest extends PostgresTest {
    private static final String DEMO = """
            {"type":"DEMO_TASK","payload":{"durationMs":10}}
            """;
    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private String base;
    private String alice;
    private String bob;
    private String admin;
    private String aliceId;
    private JdbcTemplate db;

    @BeforeAll
    void accounts() throws Exception {
        base = "http://127.0.0.1:" + application.getEnvironment().getProperty("local.server.port") + "/api/v1";
        db = application.getBean(JdbcTemplate.class);
        admin = login("admin");
        aliceId = request("POST", "/auth/register", null, credentials("alice"), null).expect(201).get("id").asString();
        request("POST", "/auth/register", null, credentials("bob"), null).expect(201);
        alice = login("alice");
        bob = login("bob");
    }

    @BeforeEach
    void reset() {
        db.execute("TRUNCATE schedules CASCADE");
        db.update("UPDATE job_capacity SET active_count=0");
        db.update("UPDATE users SET status='ACTIVE'");
    }

    @AfterAll
    void closeClient() {
        client.close();
    }

    private String credentials(String name) {
        return "{\"email\":\"" + name + "@example.org\",\"password\":\"" + PASSWORD + "\"}";
    }

    private String login(String name) throws Exception {
        var token = request("POST", "/auth/login", null, credentials(name), null).expect(200);
        assertThat(token.get("expiresIn").intValue()).isEqualTo(3600);
        return token.get("accessToken").asString();
    }

    record Reply(int status, JsonNode body) {
        JsonNode expect(int expected) {
            assertThat(status).as("Expected HTTP %d, error %s", expected, body.path("code")).isEqualTo(expected);
            return body;
        }
    }

    private Reply request(String method, String path, String token, String body, String key) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20));
        if (token != null) req.header("Authorization", "Bearer " + token);
        if (key != null) req.header("Idempotency-Key", key);
        req.header("Content-Type", "application/json").method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var res = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        var json = mapper.readTree(res.body());
        if (res.statusCode() >= 400) {
            assertThat(res.headers().firstValue("content-type").orElse("")).startsWith("application/problem+json");
            assertThat(json.path("status").asInt()).isEqualTo(res.statusCode());
            assertThat(json.has("code")).as("Problem code at %s", path).isTrue();
            assertThat(json.get("correlationId").asString()).isEqualTo(res.headers().firstValue("X-Correlation-ID").orElseThrow());
            assertThat(res.body()).doesNotContain(PASSWORD, "Exception", "passwordHash");
        }
        return new Reply(res.statusCode(), json);
    }

    private Reply get(String path, String token) throws Exception {
        return request("GET", path, token, null, null);
    }

    private Reply submit(String user, String key) throws Exception {
        return request("POST", "/jobs", user, DEMO, key);
    }

    private Reply action(String path, String token) throws Exception {
        return request("POST", path, token, null, null);
    }

    @Test
    void authenticationAndLiveStatusChecks() throws Exception {
        get("/auth/me", null).expect(401);
        get("/auth/me", alice + "x").expect(401);
        assertThat(get("/auth/me", alice).expect(200).get("role").asString()).isEqualTo("USER");
        assertThat(get("/auth/me", admin).expect(200).get("role").asString()).isEqualTo("ADMIN");
        request("POST", "/auth/register", null, credentials("ALICE"), null).expect(409);
        request("POST", "/auth/register", null, credentials("mallory").replace("}", ",\"role\":\"ADMIN\"}"), null).expect(400);
        request("POST", "/auth/login", null, credentials("unknown"), null).expect(401);
        get("/admin/users", alice).expect(403);
        get("/admin/users", admin).expect(200);
        assertThat(db.queryForObject("SELECT password_hash FROM users WHERE id=?", String.class, Long.valueOf(aliceId)))
                .startsWith("$2");
        submit(alice, null).expect(202);
        request("PATCH", "/admin/users/" + aliceId + "/status", admin, "{\"status\":\"DISABLED\"}", null).expect(200);
        get("/jobs", alice).expect(403);
        request("POST", "/auth/login", null, credentials("alice"), null).expect(403);
        assertThat(get("/admin/jobs?userId=" + aliceId, admin).expect(200).get("total").asInt()).isOne();
    }

    @Test
    void ownershipAndTerminalCancellation() throws Exception {
        String id = submit(alice, "same-key").expect(202).get("id").asString();
        String path = "/jobs/" + id;
        get(path, bob).expect(404);
        get(path, admin).expect(404);
        action(path + "/cancel", bob).expect(404);
        action(path + "/replay", bob).expect(404);
        action(path + "/replay", alice).expect(409);
        assertThat(get("/jobs?userId=" + aliceId, bob).expect(200).get("total").asInt()).isZero();
        assertThat(get("/admin" + path, admin).expect(200).get("payload").get("durationMs").asInt()).isEqualTo(10);
        action("/admin" + path + "/cancel", admin).expect(200);
        action(path + "/cancel", alice).expect(409);
        assertThat(submit(alice, "same-key").expect(200).get("state").asString()).isEqualTo("CANCELLED");
        assertThat(submit(bob, "same-key").expect(202).get("id").asString()).isNotEqualTo(id);
        assertCapacity(1);
    }

    @Test
    void schedulingFilteringAndPagination() throws Exception {
        String delayed = """
                {"type":"NOTIFICATION","priority":"HIGH","payload":{"recipient":"demo","message":"ready"},
                 "timing":{"mode":"DELAYED","delaySeconds":60}}
                """;
        var first = request("POST", "/jobs", alice, delayed, "delay").expect(202);
        assertThat(first.get("state").asString()).isEqualTo("SCHEDULED");
        assertThat(java.time.Instant.parse(first.get("scheduledAt").asString())).isEqualTo(
                java.time.Instant.parse(first.get("createdAt").asString()).plusSeconds(60));
        request("POST", "/jobs", alice, delayed, "delay").expect(200);
        var timestamp = """
                {"type":"REPORT_GENERATION","payload":{"rows":[{"amount":12}]},
                 "timing":{"mode":"TIMESTAMP","at":"2035-03-01T05:30:00+05:30"}}
                """;
        request("POST", "/jobs", alice, timestamp, "report").expect(202);
        request("POST", "/jobs", alice, timestamp.replace("05:30:00+05:30", "00:00:00Z"), "report").expect(200);
        var result = get("/jobs?priority=HIGH&status=SCHEDULED&type=NOTIFICATION&from=2000-01-01T00:00:00Z&to=2099-01-01T00:00:00Z", alice).expect(200);
        assertThat(result.get("total").asInt()).isOne();
        assertThat(get("/jobs?offset=1&limit=1", alice).expect(200).get("items").get(0).get("id")).isEqualTo(first.get("id"));
        get("/jobs?limit=101", alice).expect(400);
        get("/jobs?status=INVALID", alice).expect(400);
        action("/jobs/" + first.get("id").asString() + "/cancel", alice).expect(200);
    }

    @Test
    void validationAndErrorContracts() throws Exception {
        for (String bad : List.of("{}", "{", DEMO.replace("10", "-1"), DEMO.replace("10", "10,\"durationMs\":11"),
                DEMO.replace("10", "10,\"unknown\":1"), DEMO.replace("10", "10.5"))) {
            request("POST", "/jobs", alice, bad, null).expect(400);
        }
        submit(alice, "k".repeat(129)).expect(400);
        request("POST", "/jobs", alice, DEMO.replace("10", "\"" + "x".repeat(65536) + "\""), null).expect(413);
        request("POST", "/jobs", alice, " ".repeat(131073) + DEMO, null).expect(413);
        assertCapacity(0);
    }

    private List<Reply> race(int count, Callable<Reply> call) throws Exception {
        var barrier = new CyclicBarrier(count);
        try (var pool = Executors.newFixedThreadPool(count)) {
            var tasks = IntStream.range(0, count).mapToObj(i -> pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return call.call();
            })).toList();
            var replies = new java.util.ArrayList<Reply>();
            for (var task : tasks) replies.add(task.get(30, TimeUnit.SECONDS));
            return replies;
        }
    }

    private void assertCapacity(int expected) {
        assertThat(db.queryForObject("SELECT active_count FROM job_capacity WHERE user_id IS NULL", Integer.class))
                .isEqualTo(expected);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM job_capacity c WHERE user_id IS NOT NULL AND active_count <>
                 (SELECT count(*) FROM jobs j WHERE j.user_id=c.user_id AND state IN ('QUEUED','SCHEDULED','RUNNING','RETRY_PENDING'))
                """, Integer.class)).isZero();
    }

    @Test
    void keyedRacesAndConflictsAtQuota() throws Exception {
        var replies = race(8, () -> submit(alice, "once"));
        assertThat(replies).filteredOn(r -> r.status == 202).hasSize(1);
        assertThat(replies).filteredOn(r -> r.status == 200).hasSize(7);
        assertThat(replies.stream().map(r -> r.body.get("id")).distinct()).hasSize(1);
        submit(alice, null).expect(202);
        request("POST", "/jobs", alice, """
                {"priority":"NORMAL","payload":{"durationMs":10},"type":"DEMO_TASK","timeoutSeconds":30,
                 "timing":{"mode":"IMMEDIATE"},"maxAttempts":3}
                """, "once").expect(200);
        var conflict = request("POST", "/jobs", alice, DEMO.replace("10", "11"), "once").expect(409);
        assertThat(conflict.get("code").asString()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertCapacity(2);
    }

    @Test
    void sameKeyContendsForTheLastSystemSlotWithoutDuplicateIntent() throws Exception {
        submit(bob, null).expect(202);
        submit(bob, null).expect(202);
        var replies = race(8, () -> submit(alice, "last-slot"));
        assertThat(replies).filteredOn(r -> r.status == 202).hasSize(1);
        assertThat(replies).filteredOn(r -> r.status == 200).hasSize(7);
        var id = replies.getFirst().body.get("id").asString();
        submit(alice, "other").expect(429);
        assertCapacity(3);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(3);
        action("/jobs/" + id + "/cancel", alice).expect(200);
        assertThat(submit(alice, "last-slot").expect(200).get("state").asString()).isEqualTo("CANCELLED");
        assertCapacity(2);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(3);
    }

    @Test
    void quotaAndCancellationRacesConserveSlots() throws Exception {
        var userRace = race(6, () -> submit(alice, null));
        assertThat(userRace).filteredOn(r -> r.status == 202).hasSize(2);
        assertThat(userRace).filteredOn(r -> r.status == 429).hasSize(4);
        var globalRace = race(6, () -> submit(bob, null));
        assertThat(globalRace).filteredOn(r -> r.status == 202).hasSize(1);
        assertThat(globalRace).filteredOn(r -> r.status == 429).hasSize(5);
        assertCapacity(3);
        var id = globalRace.stream().filter(r -> r.status == 202).findFirst().orElseThrow().body.get("id").asString();
        var cancels = race(5, () -> action("/jobs/" + id + "/cancel", bob));
        assertThat(cancels).filteredOn(r -> r.status == 200).hasSize(1);
        assertThat(cancels).filteredOn(r -> r.status == 409).hasSize(4);
        assertCapacity(2);
        submit(bob, null).expect(202);
        assertCapacity(3);
    }

    @Test
    void failedFixtureReplaysWithoutMutatingSource() throws Exception {
        long id = db.queryForObject("""
                INSERT INTO jobs(user_id,type,payload,state,priority,max_attempts,timeout_seconds,finished_at)
                VALUES (?, 'DEMO_TASK','{"durationMs":10}','FAILED','LOW',3,30,now()) RETURNING id
                """, Long.class, Long.valueOf(aliceId));
        assertThat(get("/admin/dead-letter", admin).expect(200).get("total").asInt()).isOne();
        for (String prefix : List.of("", "/admin")) {
            var replay = action(prefix + "/jobs/" + id + "/replay", prefix.isEmpty() ? alice : admin).expect(202);
            assertThat(replay.get("userId").asString()).isEqualTo(aliceId);
            assertThat(replay.get("replayOfJobId").asString()).isEqualTo(Long.toString(id));
            assertThat(replay.get("state").asString()).isEqualTo("QUEUED");
            assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE job_id=?", Integer.class,
                    Long.parseLong(replay.get("id").asString()))).isOne();
        }
        assertThat(get("/jobs/" + id, alice).expect(200).get("state").asString()).isEqualTo("FAILED");
        action("/jobs/" + id + "/replay", alice).expect(429);
        action("/admin/jobs/" + id + "/replay", admin).expect(429);
        assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE replay_of_job_id=?", Integer.class, id)).isEqualTo(2);
        assertCapacity(2);
    }

    @Test
    void rejectsExpiredOrMisdirectedTokens() throws Exception {
        var encoder = application.getBean(JwtEncoder.class);
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        for (String invalid : List.of("expiration", "issuer", "audience")) {
            var claims = JwtClaimsSet.builder().subject(aliceId).issuedAt(Instant.now().minusSeconds(60))
                    .issuer(invalid.equals("issuer") ? "other" : "taskforge")
                    .audience(List.of(invalid.equals("audience") ? "other" : "taskforge-api"))
                    .expiresAt(Instant.now().plusSeconds(invalid.equals("expiration") ? -10 : 600)).build();
            String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
            get("/auth/me", token).expect(401);
        }
    }

    @Test
    void conflictingConcurrentKeysHaveOneWinner() throws Exception {
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var replies = race(6, () -> request("POST", "/jobs", alice,
                DEMO.replace("10", Integer.toString(sequence.incrementAndGet())), "contended"));
        assertThat(replies).filteredOn(r -> r.status == 202).hasSize(1);
        assertThat(replies).filteredOn(r -> r.status == 409).hasSize(5);
        assertCapacity(1);
    }

    @Test
    void cancellationRechecksStateAfterWaitingForAConcurrentWriter() throws Exception {
        application.getBean(com.taskforge.jobs.WorkerRegistry.class).register();
        long id = Long.parseLong(submit(alice, null).expect(202).get("id").asString());
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var writer = connection.prepareStatement("UPDATE jobs SET state='RUNNING',worker_id=(SELECT id FROM workers LIMIT 1),lease_until=now(),deadline_at=now() WHERE id=?");
             var executor = Executors.newSingleThreadExecutor()) {
            connection.setAutoCommit(false);
            writer.setLong(1, id);
            writer.executeUpdate();
            var pending = executor.submit(() -> action("/jobs/" + id + "/cancel", alice));
            try (var check = connection.createStatement()) {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean blocked = false;
                while (!blocked && System.nanoTime() < until) {
                    try (var result = check.executeQuery("""
                            SELECT EXISTS (SELECT 1 FROM pg_locks
                            WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                            """)) {
                        result.next();
                        blocked = result.getBoolean(1);
                    }
                    if (!blocked) Thread.sleep(20);
                }
                assertThat(blocked).isTrue();
            } finally {
                connection.commit();
            }
            pending.get(10, TimeUnit.SECONDS).expect(409);
        }
        assertCapacity(1);
        db.update("""
                UPDATE jobs SET state='RETRY_PENDING',retry_at=now(),worker_id=NULL,
                    lease_until=NULL,deadline_at=NULL WHERE id=?
                """, id);
        action("/jobs/" + id + "/cancel", alice).expect(200);
        assertCapacity(0);
    }

    @Test
    void outboxFailureRollsBackAcceptanceAndKey() throws Exception {
        db.execute("ALTER TABLE outbox_events ADD CONSTRAINT fail_outbox CHECK (false) NOT VALID");
        try {
            submit(alice, "intent").expect(503);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs", Integer.class)).isZero();
            assertCapacity(0);
        } finally {
            db.execute("ALTER TABLE outbox_events DROP CONSTRAINT fail_outbox");
        }
        submit(alice, "intent").expect(202);
        submit(alice, "intent").expect(200);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isOne();
        assertCapacity(1);
    }

    @Test
    void databaseFailuresRollBackReservationsAndCancellation() throws Exception {
        // Simulate an insert failure after both counters have been incremented.
        db.execute("ALTER TABLE jobs ADD CONSTRAINT reject_insert CHECK (false) NOT VALID");
        try {
            submit(alice, "rollback").expect(503);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs", Integer.class)).isZero();
            assertCapacity(0);
        } finally {
            db.execute("ALTER TABLE jobs DROP CONSTRAINT reject_insert");
        }

        var id = submit(alice, "rollback").expect(202).get("id").asString();
        String path = "/jobs/" + id;
        db.execute("ALTER TABLE job_capacity ADD CONSTRAINT reject_release CHECK (active_count > 0) NOT VALID");
        try {
            action(path + "/cancel", alice).expect(503);
            assertThat(get(path, alice).expect(200).get("state").asString()).isEqualTo("QUEUED");
            assertCapacity(1);
        } finally {
            db.execute("ALTER TABLE job_capacity DROP CONSTRAINT reject_release");
        }
        action(path + "/cancel", alice).expect(200);
        assertCapacity(0);
    }

    @Test
    void distinctOwnersCompeteForLastGlobalSlotAndCanStillRepeat() throws Exception {
        submit(alice, "first").expect(202);
        submit(bob, "first").expect(202);
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var replies = race(8, () -> submit(sequence.getAndIncrement() % 2 == 0 ? alice : bob, null));
        assertThat(replies).filteredOn(r -> r.status == 202).hasSize(1);
        assertThat(replies).filteredOn(r -> r.status == 429).hasSize(7);
        var repeats = race(6, () -> submit(sequence.getAndIncrement() % 2 == 0 ? alice : bob, "first"));
        assertThat(repeats).allMatch(r -> r.status == 200);
        assertThat(repeats.stream().map(r -> r.body.get("id")).distinct()).hasSize(2);
        assertCapacity(3);
        assertThat(db.queryForObject("SELECT count(*) FROM jobs", Integer.class)).isEqualTo(3);
    }

    @Test
    void adminMutationsAndDeadLetterAccessRequireAdmin() throws Exception {
        String id = submit(alice, "private").expect(202).get("id").asString();
        get("/admin/jobs/" + id, bob).expect(403);
        get("/admin/dead-letter", bob).expect(403);
        action("/admin/jobs/" + id + "/cancel", bob).expect(403);
        action("/admin/jobs/" + id + "/replay", bob).expect(403);
        request("PATCH", "/admin/users/" + aliceId + "/status", bob, "{\"status\":\"DISABLED\"}", null).expect(403);
        get("/auth/me", alice).expect(200);
        assertCapacity(1);
    }

    @Test
    void acceptsExactly64KiBAndRejectsOneExtraUtf8Byte() throws Exception {
        String prefix = "{\"csv\":\"name\\n" + ("x".repeat(4096) + "\\n").repeat(15);
        String suffix = "\"}";
        String value = prefix + "a".repeat(65536 - prefix.length() - suffix.length()) + suffix;
        String body = "{\"type\":\"CSV_PROCESSING\",\"payload\":" + value + "}";
        request("POST", "/jobs", alice, body, null).expect(202);
        request("POST", "/jobs", alice, body.replaceFirst("x", "é"), null).expect(413);
        assertCapacity(1);
    }

    @Test
    void equalDecimalAmountsNormalizeToTheSameRequest() throws Exception {
        String report = """
                {"type":"REPORT_GENERATION","payload":{"rows":[{"amount":100}]}}
                """;
        request("POST", "/jobs", alice, report, "decimal").expect(202);
        request("POST", "/jobs", alice, report.replace("100", "100.0"), "decimal").expect(200);
        request("POST", "/jobs", alice, report.replace("100", "1e2"), "decimal").expect(200);
        request("POST", "/jobs", alice, report.replace("100", "100.0001"), "decimal").expect(409);
        assertCapacity(1);
    }

    @Test
    void missingAccountStoreFailsClosedWithSanitizedProblem() throws Exception {
        db.execute("ALTER TABLE users RENAME TO offline_accounts");
        try {
            get("/jobs", alice).expect(503);
        } finally {
            db.execute("ALTER TABLE offline_accounts RENAME TO users");
        }
        get("/jobs", alice).expect(200);
    }

    @Test
    void repeatedSubmissionAndCancellationDoNotInvertLocks() throws Exception {
        String id = submit(alice, "race").expect(202).get("id").asString();
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var replies = race(8, () -> sequence.getAndIncrement() == 0
                ? action("/jobs/" + id + "/cancel", alice) : submit(alice, "race"));
        assertThat(replies).allMatch(r -> r.status == 200 && r.body.get("id").asString().equals(id));
        assertThat(submit(alice, "race").expect(200).get("state").asString()).isEqualTo("CANCELLED");
        assertCapacity(0);
        assertThat(db.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname=current_database()", Long.class))
                .isZero();
    }

    @Test
    void scopesAttemptHistoryAndResults() throws Exception {
        application.getBean(com.taskforge.jobs.WorkerRegistry.class).register();
        String path = "/jobs/" + submit(alice, null).expect(202).get("id").asString();
        for (String suffix : List.of("/attempts", "/result")) {
            get(path + suffix, null).expect(401);
            get(path + suffix, bob).expect(404);
            get(path + suffix, admin).expect(404);
            get("/admin" + path + suffix, alice).expect(403);
        }
        get(path + "/result", alice).expect(409);
        get(path + "/attempts?limit=0", alice).expect(400);
        assertThat(get(path + "/attempts", alice).expect(200).get("total").asInt()).isZero();
        db.execute("""
                WITH a AS (
                  INSERT INTO job_attempts(job_id,attempt_number,worker_id,ownership_version,started_at,
                      deadline_at,finished_at,outcome)
                  SELECT id,1,(SELECT id FROM workers LIMIT 1),1,now(),now()+interval '30 seconds',now(),'COMPLETED'
                  FROM jobs RETURNING id,job_id
                )
                INSERT INTO job_results(job_id,attempt_id,result) SELECT job_id,id,'{"elapsedMs":10}' FROM a
                """);
        get(path + "/attempts", bob).expect(404);
        get(path + "/result", bob).expect(404);
        assertThat(get(path + "/attempts?offset=1", alice).expect(200).get("items").size()).isZero();
        assertThat(get(path + "/attempts", alice).expect(200).at("/items/0/outcome").asString()).isEqualTo("COMPLETED");
        assertThat(get("/admin" + path + "/result", admin).expect(200).at("/result/elapsedMs").asInt()).isEqualTo(10);
        get(path + "/result", alice).expect(200);
        get("/admin" + path + "/attempts", admin).expect(200);
    }

    @Test
    void workerRegistryRequiresAdminAndReportsStaleHealth() throws Exception {
        String route = "/admin/workers";
        get(route, null).expect(401);
        get(route, alice).expect(403);
        application.getBean(com.taskforge.jobs.WorkerRegistry.class).register();
        db.update("UPDATE workers SET last_heartbeat_at=now()-interval '31 seconds'");
        var page = get(route + "?health=STALE&limit=1", admin).expect(200);
        assertThat(page.get("total").asInt()).isOne();
        assertThat(page.at("/items/0/health").asString()).isEqualTo("STALE");
        assertThat(get(route + "?offset=1", admin).expect(200).get("items").isEmpty()).isTrue();
        get(route + "?health=INVALID", admin).expect(400);
        get(route + "?limit=101", admin).expect(400);
    }

    @Test
    void scheduleManagement() throws Exception {
        String path = "/schedules";
        String body = DEMO.replace("{\"type\"", "{\"cron\":\"0 * * * * *\",\"type\"");
        request("POST", path, null, body, null).expect(401);
        request("POST", path, alice, body.replace("0 *", "*/10 *"), null).expect(400);
        request("POST", path, alice, body.replace("\"cron\"", "\"zone\":\"Nowhere\",\"cron\""), null).expect(400);
        for (String invalid : List.of("0 * * * *", "60 * * * * *", "0 0 0 31 2 *", "0,30 * * * * *", "@daily")) {
            request("POST", path, alice, body.replace("0 * * * * *", invalid), null).expect(400);
        }
        var created = request("POST", path, alice, body, null).expect(201);
        assertThat(created.get("zone").asString()).isEqualTo("UTC");
        String item = path + "/" + created.get("id").asString();
        for (String suffix : List.of("", "/jobs", "/events")) {
            request("GET", item + suffix, bob, null, null).expect(404);
            request("GET", item + suffix, alice, null, null).expect(200);
        }
        request("POST", item + "/pause", bob, null, null).expect(404);
        request("PATCH", item, bob, "{}", null).expect(404);
        request("PATCH", item, alice, "{\"timeoutSeconds\":0}", null).expect(400);
        request("PATCH", item, alice, "{\"timing\":{}}", null).expect(400);
        var patch = request("PATCH", item, alice, "{\"zone\":\"Asia/Kolkata\",\"priority\":\"HIGH\"}", null).expect(200);
        assertThat(patch.get("priority").asString()).isEqualTo("HIGH");
        request("POST", item + "/pause", alice, null, null).expect(200);
        request("POST", item + "/pause", alice, null, null).expect(409);
        request("GET", item + "/events?limit=101", alice, null, null).expect(400);
        var page = request("GET", path + "?state=PAUSED&type=DEMO_TASK&limit=1", alice, null, null).expect(200);
        assertThat(page.get("total").asInt()).isOne();
        request("POST", item + "/resume", bob, null, null).expect(404);
        request("POST", item + "/resume", alice, null, null).expect(200);
        request("POST", item + "/resume", alice, null, null).expect(409);
        request("POST", item + "/pause", alice, null, null).expect(200);
        request("GET", item + "/jobs?offset=-1", alice, null, null).expect(400);
        request("GET", path + "?limit=0", alice, null, null).expect(400);
        for (int i = 0; i < 19; i++) request("POST", path, alice, body, null).expect(201);
        var second = request("GET", path + "?offset=19&limit=1", alice, null, null).expect(200);
        assertThat(second.get("items").get(0).get("id")).isEqualTo(created.get("id"));
        assertThat(request("GET", path, bob, null, null).expect(200).get("total").asInt()).isZero();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var create = pool.submit(() -> request("POST", path, alice, body, null).status());
            var resume = pool.submit(() -> request("POST", item + "/resume", alice, null, null).status());
            assertThat(List.of(create.get(), resume.get())).containsExactlyInAnyOrderElementsOf(
                    create.get() == 201 ? List.of(201, 429) : List.of(429, 200));
        }
        request("POST", path, alice, body, null).expect(429);
    }

    @Test
    void analyticsScopesHistoryAndValidatesWindows() throws Exception {
        submit(alice, "sensitive-key").expect(202);
        submit(bob, null).expect(202);
        get("/admin/analytics", alice).expect(403);
        get("/analytics/overview", null).expect(401);
        for (String path : List.of("overview", "timeseries", "job-types")) {
            var rows = get("/analytics/" + path + "?userId=1", alice).expect(200);
            assertThat(rows.get(0).get("count").asInt()).isOne();
            assertThat(rows.toString()).doesNotContain("userId", "payload", "sensitive-key");
        }
        var all = get("/admin/analytics", admin).expect(200);
        assertThat(all.get("overview").get(0).get("count").asInt()).isEqualTo(2);
        assertThat(all.get("timeseries").get(0).get("count").asInt()).isEqualTo(2);
        db.update("UPDATE jobs SET created_at='2025-01-01T00:00:00Z'");
        String range = "?from=2025-01-01T00:00:00Z&to=2025-01-02T00:00:00Z";
        assertThat(get("/analytics/timeseries" + range + "&bucket=HOUR", alice).expect(200).size()).isOne();
        assertThat(get("/analytics/overview?to=2025-01-01T00:00:00Z", alice).expect(200).size()).isZero();
        get("/analytics/timeseries?bucket=SECOND", alice).expect(400);
        get("/analytics/overview?from=bad", alice).expect(400);
        get("/admin/analytics" + range.replace("01-02", "05-02"), admin).expect(400);
        db.update("UPDATE users SET status='DISABLED' WHERE id=?", Long.parseLong(aliceId));
        get("/analytics/overview", alice).expect(403);
    }

    @Test
    void jobLogsContainOnlyServerCorrelationAndStage() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(com.taskforge.api.JobLog.class);
        var capture = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try {
            var id = submit(alice, "private-submission-key").expect(202).get("id").asString();
            submit(alice, "private-submission-key").expect(200);
            assertThat(capture.list).hasSize(1);
            var event = capture.list.getFirst();
            assertThat(event.getFormattedMessage()).isEqualTo("accepted");
            assertThat(event.getKeyValuePairs()).hasSize(1);
            var correlation = event.getKeyValuePairs().getFirst();
            assertThat(correlation.key).isEqualTo("correlationId");
            assertThat(correlation.value).isEqualTo("job-" + id);
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void countsJobsOnceAcrossAttemptsAndHalfOpenUtcBuckets() throws Exception {
        String window = "?from=2026-01-01T00:00:00Z&to=2026-01-01T02:00:00Z";
        db.update("""
                INSERT INTO jobs(user_id,type,priority,state,payload,created_at,finished_at,attempt_count,max_attempts,timeout_seconds)
                SELECT ?,kind,'NORMAL',state,'{}',created,created+interval '10 seconds',attempts,3,30
                FROM (VALUES
                  ('COMPLETED','DEMO_TASK',timestamptz '2026-01-01 01:00:00+01',2),
                  ('CANCELLED','NOTIFICATION',timestamptz '2026-01-01 00:59:59.999999Z',0),
                  ('FAILED','DEMO_TASK',timestamptz '2026-01-01 01:00:00Z',3),
                  ('FAILED','DEMO_TASK',timestamptz '2026-01-01 02:00:00Z',1)
                ) AS sample(state,kind,created,attempts)
                """, Long.parseLong(aliceId));
        for (String route : List.of("overview", "job-types", "timeseries")) {
            String path = "/analytics/" + route + window;
            get(path, null).expect(401);
            assertThat(get(path, bob).expect(200).size()).isZero();
            assertThat(get(path, admin).expect(200).size()).isZero();
        }
        assertThat(get("/analytics/overview" + window, alice).expect(200)).isEqualTo(mapper.readTree("""
                [{"state":"CANCELLED","count":1},{"state":"COMPLETED","count":1},{"state":"FAILED","count":1}]
                """));
        assertThat(get("/analytics/job-types" + window, alice).expect(200)).isEqualTo(mapper.readTree("""
                [{"type":"DEMO_TASK","count":2},{"type":"NOTIFICATION","count":1}]
                """));
        var series = get("/analytics/timeseries" + window + "&bucket=HOUR", alice).expect(200);
        assertThat(series.size()).isEqualTo(2);
        assertThat(series.get(0).get("count").asInt()).isEqualTo(2);
        assertThat(series.get(1).get("count").asInt()).isOne();
        assertThat(Instant.parse(series.get(1).get("bucket").asString())).isEqualTo(Instant.parse("2026-01-01T01:00:00Z"));
        assertThat(get("/admin/analytics" + window + "&bucket=HOUR", admin).expect(200).get("timeseries"))
                .isEqualTo(series);
    }
}
