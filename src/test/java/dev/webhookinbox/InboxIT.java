package dev.webhookinbox;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.mongodb.ExplainVerbosity;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(35)
class InboxIT {

    private static final MongoDBContainer MONGO = new MongoDBContainer("mongo:8.0.38");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    Path secretDirectory;

    private String database;
    private int port;
    private TestDestination destination;
    private ConfigurableApplicationContext app;
    private InboxStore store;

    @BeforeAll
    static void startMongo() {
        MONGO.start();
    }

    @AfterAll
    static void stopMongo() {
        MONGO.close();
        HTTP.shutdownNow();
    }

    @BeforeEach
    void startApp() throws Exception {
        database = "test_" + UUID.randomUUID().toString().replace("-", "");
        destination = new TestDestination(0);
        startApp(0);
    }

    @AfterEach
    void stopApp() {
        try {
            if (app != null) {
                try {
                    app.getBean(MongoTemplate.class).getDb().drop();
                } finally {
                    app.close();
                }
            }
        } finally {
            if (destination != null) {
                destination.close();
            }
        }
    }

    @Test
    void persistsRawJsonAndRedactsHeadersAcrossApplicationRestart() throws Exception {
        configure("capture", null, 3);
        String raw = "  [1,{\"type\":\"payment\",\"note\":\"café\"}]\n";
        var first = send("POST", "/hooks/capture", raw, Map.of(
                "Content-Type", "application/vnd.example+json; charset=UTF-8",
                "X-GitHub-Delivery", "delivery-7", "X-GitHub-Event", "payment",
                "Authorization", "Bearer synthetic-token", "X-Api-Key", "synthetic-key",
                "Cookie", "session=synthetic", "X-Hub-Signature-256", "synthetic-signature"), 202);
        String id = first.get("id").asString();
        restart(0);
        var detail = detail(id);
        assertEquals(raw, detail.get("payload").asString());
        assertEquals("payment", detail.at("/event/eventType").asString());
        assertEquals("CAPTURED", detail.at("/event/state").asString());
        assertEquals("delivery-7", detail.at("/headers/x-github-delivery/0").asString());
        for (String forbidden : List.of("authorization", "x-api-key", "cookie", "x-hub-signature-256")) {
            assertFalse(detail.get("headers").has(forbidden));
        }
        assertEquals(id, send("GET", "/api/endpoints/capture/events", null, Map.of(), 200).get(0).get("id").asString());
    }

    @Test
    void rejectsInvalidBodiesAndUntrustedBrowserRequests() throws Exception {
        configure("capture", null, 2);
        send("POST", "/hooks/capture", "{}", Map.of("Content-Type", "text/plain"), 415);
        send("POST", "/hooks/capture", "{}", Map.of(), 415);
        send("POST", "/hooks/capture", "{}", Map.of("Content-Type", "application/json", "Content-Encoding", "gzip"), 415);
        send("POST", "/hooks/capture", "{} {}", Map.of("Content-Type", "application/json"), 400);
        send("POST", "/hooks/capture", "{", Map.of("Content-Type", "application/json"), 400);
        send("POST", "/hooks/capture", " ".repeat(1025), Map.of("Content-Type", "application/json"), 413);
        var chunked = request("POST", "/hooks/capture",
                HttpRequest.BodyPublishers.ofInputStream(() ->
                        new java.io.ByteArrayInputStream(" ".repeat(1025).getBytes(StandardCharsets.UTF_8))),
                Map.of("Content-Type", "application/json"));
        assertEquals(413, chunked.statusCode());
        send("GET", "/api/endpoints/capture/events", null, Map.of("Origin", "https://example.invalid"), 403);
        assertTrue(send("GET", "/api/endpoints/capture/events", null, Map.of(), 200).isEmpty());
    }

    @Test
    void deduplicatesConcurrentSubmissionsWithinOneEndpoint() throws Exception {
        configure("dedup", "/ok", 3);
        configure("other", null, 3);
        int clients = 16;
        var ready = new CountDownLatch(clients);
        var go = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
            for (int index = 0; index < clients; index++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    return request("POST", "/hooks/dedup", HttpRequest.BodyPublishers.ofString("{\"a\":1}"),
                            Map.of("Content-Type", "application/json", "X-Webhook-Event-Id", "provider-1"));
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            var ids = new java.util.HashSet<String>();
            int accepted = 0;
            for (var task : tasks) {
                var response = task.get(10, TimeUnit.SECONDS);
                assertTrue(response.statusCode() == 200 || response.statusCode() == 202, response.body());
                accepted += response.statusCode() == 202 ? 1 : 0;
                ids.add(JSON.readTree(response.body()).get("id").asString());
            }
            assertEquals(1, accepted);
            assertEquals(1, ids.size());
            assertEquals(clients - 1L, store.event(ids.iterator().next()).getLong("duplicateReceipts"));
        }
        submit("dedup", "provider-1", "{\"a\":2}", 409);
        submit("other", "provider-1", "{\"a\":2}", 202);
        assertEquals(1, store.inbox("dedup", 50).size());
    }

    @Test
    void onlyOneOfTwentyFourContendersCanClaimOneJob() throws Exception {
        configure("race", "/ok", 3);
        String id = submit("race", "race-1", "{}", 202).get("id").asString();
        int contenders = 24;
        var ready = new CountDownLatch(contenders);
        var go = new CountDownLatch(1);
        List<InboxStore.Claim> claims = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<InboxStore.Claim>>();
            for (int index = 0; index < contenders; index++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    return store.claim(Instant.now(), Duration.ofSeconds(15));
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for (var task : tasks) {
                var claim = task.get(10, TimeUnit.SECONDS);
                if (claim != null) {
                    claims.add(claim);
                }
            }
        }
        assertEquals(1, claims.size());
        assertEquals(id, claims.getFirst().id());
        assertEquals(1, store.event(id).getInteger("attempt"));
        System.out.println("Claim race: " + contenders + " contenders, " + claims.size() + " successful claim");
    }

    @Test
    void queueIndexAvoidsScanningTerminalEvents() throws Exception {
        configure("index", "/ok", 3);
        submit("index", "index-1", "{}", 202);
        var events = app.getBean(MongoTemplate.class).getCollection("events");
        var terminal = new ArrayList<Document>();
        for (int index = 0; index < 2000; index++) {
            terminal.add(new Document("state", "DELIVERED"));
        }
        events.insertMany(terminal);

        var due = and(eq("state", "QUEUED"), lte("availableAt", Date.from(Instant.now())));
        var order = ascending("availableAt", "_id");
        var scan = events.find(due).sort(order).limit(1).hint(new Document("$natural", 1))
                .explain(ExplainVerbosity.EXECUTION_STATS).get("executionStats", Document.class);
        var indexed = events.find(due).sort(order).limit(1).hintString("delivery_due")
                .explain(ExplainVerbosity.EXECUTION_STATS).get("executionStats", Document.class);
        assertEquals(1, scan.getInteger("nReturned"));
        assertEquals(1, indexed.getInteger("nReturned"));
        assertEquals(2001, scan.getInteger("totalDocsExamined"));
        assertEquals(1, indexed.getInteger("totalDocsExamined"));
        System.out.printf("Claim query: returned=1 natural_docs=%d indexed_docs=%d indexed_keys=%d%n",
                scan.getInteger("totalDocsExamined"), indexed.getInteger("totalDocsExamined"),
                indexed.getInteger("totalKeysExamined"));
    }

    @Test
    void runningWorkersRetryTwoFailuresThenDeliverWithOneKey() throws Exception {
        restart(3);
        configure("retry", "/retry", 4);
        String payload = "{\"demo\":[1,2,3]}";
        String id = send("POST", "/hooks/retry", payload,
                Map.of("Content-Type", "application/json", "X-Webhook-Event-Id", "retry-1",
                        "Authorization", "Bearer synthetic-token"), 202).get("id").asString();
        var detail = awaitState(id, "DELIVERED");
        assertEquals(List.of(500, 500, 204), detail.get("history").values().stream()
                .map(attempt -> attempt.get("httpStatus").asInt()).toList());
        int lowerBound = 100;
        List<Long> gaps = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            var failure = detail.get("history").get(index);
            var next = detail.get("history").get(index + 1);
            long gap = Duration.between(Instant.parse(failure.get("finishedAt").asString()),
                    Instant.parse(next.get("startedAt").asString())).toMillis();
            assertTrue(gap >= lowerBound, "retry started before the jitter lower bound");
            gaps.add(gap);
            lowerBound *= 2;
        }
        System.out.println("Retry: HTTP [500, 500, 204], retry gap ms " + gaps);
        assertEquals(3, destination.requests("/retry").size());
        for (var request : destination.requests("/retry")) {
            assertEquals(id, request.idempotencyKey());
            assertEquals(payload, request.payload());
            assertNull(request.authorization());
        }
    }

    @Test
    void destinationAcceptsRequestWithoutRespondingAndAttemptTimesOut() throws Exception {
        restart(1);
        configure("timeout", "/timeout", 1);
        String id = submit("timeout", "timeout-1", "{}", 202).get("id").asString();
        var detail = awaitState(id, "DEAD_LETTER");
        var history = detail.get("history").get(0);
        assertEquals("TIMEOUT", history.get("outcome").asString());
        assertEquals(id, destination.requests("/timeout").getFirst().idempotencyKey());
        long elapsed = Duration.between(Instant.parse(history.get("startedAt").asString()),
                Instant.parse(history.get("finishedAt").asString())).toMillis();
        assertTrue(elapsed >= 700 && elapsed < 3000, "timeout elapsed: " + elapsed + " ms");
        System.out.println("Accepted without response: timeout recorded in " + elapsed + " ms");
    }

    @Test
    void recoversAClaimAbandonedBeforeSending() throws Exception {
        configure("abandoned", "/ok", 2);
        String id = submit("abandoned", "abandoned-1", "{}", 202).get("id").asString();
        var lostClaim = store.claim(Instant.now(), Duration.ofMillis(400));
        assertNotNull(lostClaim);
        assertTrue(destination.requests("/ok").isEmpty());

        restart(2);
        var detail = awaitState(id, "DELIVERED");
        assertEquals(List.of("LEASE_EXPIRED", "DELIVERED"), outcomes(detail));
        assertEquals(1, destination.requests("/ok").size());
        assertFalse(store.finish(lostClaim, "HTTP_ERROR", 500, true, Instant.now(), Duration.ZERO));
    }

    @Test
    void resendsWithSameIdWhenWorkerDisappearsAfterDestinationAccepted() throws Exception {
        configure("unknown", "/ok", 3);
        String id = submit("unknown", "unknown-1", "{}", 202).get("id").asString();
        var claim = store.claim(Instant.now(), Duration.ofMillis(850));
        assertEquals(204, app.getBean(DeliveryWorkers.class).forward(claim).status());
        assertEquals("RUNNING", store.event(id).getString("state"));
        assertEquals(1, destination.requests("/ok").size());

        restart(2);
        var detail = awaitState(id, "DELIVERED");
        assertEquals(List.of("LEASE_EXPIRED", "DELIVERED"), outcomes(detail));
        assertEquals(List.of(id, id), destination.requests("/ok").stream()
                .map(TestDestination.Request::idempotencyKey).toList());
    }

    @Test
    void stopsAtRetryLimitAndReplaysDeadLetterWithoutChangingId() throws Exception {
        restart(2);
        configure("dead", "/retry", 2);
        String id = submit("dead", "dead-1", "{}", 202).get("id").asString();
        var exhausted = awaitState(id, "DEAD_LETTER");
        assertEquals(List.of("HTTP_ERROR", "HTTP_ERROR"), outcomes(exhausted));
        assertEquals(2, exhausted.at("/event/attempt").asInt());
        assertEquals(2, destination.requests("/retry").size());

        send("POST", "/api/events/" + id + "/replay", null, Map.of(), 202);
        var delivered = awaitState(id, "DELIVERED");
        assertEquals(2, delivered.at("/event/run").asInt());
        assertEquals(1, delivered.at("/event/attempt").asInt());
        assertEquals(List.of("HTTP_ERROR", "HTTP_ERROR", "DELIVERED"), outcomes(delivered));
        assertEquals(List.of(id, id, id), destination.requests("/retry").stream()
                .map(TestDestination.Request::idempotencyKey).toList());
        send("POST", "/api/events/" + id + "/replay", null, Map.of(), 409);
    }

    @Test
    void expiredFinalAttemptBecomesDeadLetterWithoutExtraSend() throws Exception {
        configure("last", "/ok", 1);
        String id = submit("last", "last-1", "{}", 202).get("id").asString();
        assertNotNull(store.claim(Instant.now(), Duration.ofMillis(200)));
        restart(2);
        assertEquals(List.of("LEASE_EXPIRED"), outcomes(awaitState(id, "DEAD_LETTER")));
        assertTrue(destination.requests("/ok").isEmpty());
    }

    @Test
    void workersResumeWhenMongoReturnsAndApiReturns503DuringPause() throws Exception {
        restart(1);
        configure("outage", "/ok", 3);
        var docker = DockerClientFactory.instance().client();
        String container = MONGO.getContainerId();
        docker.pauseContainerCmd(container).exec();
        try {
            send("POST", "/hooks/outage", "{}", Map.of("Content-Type", "application/json"), 503);
            assertTrue(destination.requests("/ok").isEmpty());
        } finally {
            docker.unpauseContainerCmd(container).exec();
        }
        String id = submit("outage", "outage-1", "{}", 202).get("id").asString();
        assertEquals(List.of("DELIVERED"), outcomes(awaitState(id, "DELIVERED")));
    }

    @Test
    void rejectsUnapprovedDestinationsAtConfigurationAndSendTimeAndDoesNotFollowRedirects() throws Exception {
        restart(1);
        String external = JSON.writeValueAsString(Map.of("destination", "http://example.invalid:9090"));
        send("PUT", "/api/endpoints/forbidden", external, Map.of("Content-Type", "application/json"), 400);

        var stored = store.configure("old-config", "http://example.invalid:9090", 3);
        var receipt = store.capture(stored, null, null, "application/json", "{}".getBytes(StandardCharsets.UTF_8),
                Map.of(), Instant.now());
        assertEquals(List.of("DESTINATION_NOT_ALLOWED"), outcomes(awaitState(receipt.id(), "DEAD_LETTER")));

        configure("redirect", "/redirect", 3);
        String id = submit("redirect", "redirect-1", "{}", 202).get("id").asString();
        var detail = awaitState(id, "DEAD_LETTER");
        assertEquals(307, detail.at("/history/0/httpStatus").asInt());
        assertEquals(1, detail.get("history").size());
        assertTrue(destination.requests("/redirect-target").isEmpty());
    }


    @Test
    void standardSignaturesUseOriginalBytesAndPersistReplayProtection() throws Exception {
        byte[] key = "synthetic-test-signing-key-32bytes".getBytes(StandardCharsets.UTF_8);
        writeSecret("signed", "whsec_" + Base64.getEncoder().encodeToString(key));
        send("PUT", "/api/endpoints/signed", "{\"signingScheme\":\"STANDARD\"}",
                Map.of("Content-Type", "application/json"), 200);

        String body = "  {\"message\":\"café\", \"json\":[1,2]}\n";
        long now = Instant.now().getEpochSecond();
        var signed = standardHeaders("msg_123", now, key, body);
        var accepted = send("POST", "/hooks/signed", body, signed, 202);
        String id = accepted.get("id").asString();

        send("POST", "/hooks/signed", body.strip(), signed, 401);
        send("POST", "/hooks/signed", body, standardHeaders("expired", now - 301, key, body), 401);
        send("POST", "/hooks/signed", body, standardHeaders("future", now + 305, key, body), 401);
        var changedId = new java.util.HashMap<>(signed);
        changedId.put("webhook-id", "different");
        send("POST", "/hooks/signed", body, changedId, 401);

        restart(0);
        var duplicate = send("POST", "/hooks/signed", body,
                standardHeaders("msg_123", now, key, body), 200);
        assertEquals(id, duplicate.get("id").asString());
        assertEquals("msg_123", detail(id).at("/event/externalId").asString());
        assertFalse(detail(id).get("headers").has("webhook-signature"));
        send("POST", "/hooks/signed", "[]", standardHeaders("msg_123", now, key, "[]"), 409);
        assertEquals(1, store.inbox("signed", 50).size());
        Files.delete(secretDirectory.resolve("signed"));
        send("POST", "/hooks/signed", body, signed, 503);
    }

    @Test
    void githubSignatureRejectsTamperingAndChangingDeliveryIdDoesNotBypassDeduplication() throws Exception {
        String key = "synthetic-github-test-secret";
        writeSecret("github", key);
        send("PUT", "/api/endpoints/github", "{\"signingScheme\":\"GITHUB\"}",
                Map.of("Content-Type", "application/json"), 200);
        String body = "{\"action\":\"opened\"}";
        String hmac = "sha256=" + HexFormat.of().formatHex(sign(key.getBytes(StandardCharsets.UTF_8), body));
        var signed = Map.of("Content-Type", "application/json", "X-GitHub-Delivery", "gh-original",
                "X-Hub-Signature-256", hmac);
        String id = send("POST", "/hooks/github", body, signed, 202).get("id").asString();
        send("POST", "/hooks/github", "{\"action\":\"closed\"}", signed, 401);
        var replay = new java.util.HashMap<>(signed);
        replay.put("X-GitHub-Delivery", "gh-replay");
        assertEquals(id, send("POST", "/hooks/github", body, replay, 200).get("id").asString());
        assertEquals("gh-original", detail(id).at("/event/externalId").asString());
    }

    @Test
    void signedEndpointCannotBeEnabledWithAnUnsafeOrMissingSecret() throws Exception {
        String config = "{\"signingScheme\":\"GITHUB\"}";
        send("PUT", "/api/endpoints/no-secret", config, Map.of("Content-Type", "application/json"), 400);
        Path file = writeSecret("unsafe", "synthetic-test-signing-secret");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        send("PUT", "/api/endpoints/unsafe", config, Map.of("Content-Type", "application/json"), 400);
        assertNull(store.endpoint("unsafe"));
    }

    @Test
    void staleCompletionIsRejectedBeforeRecoveryAndWhileNewWorkerOwnsJob() throws Exception {
        configure("stale", "/ok", 3);
        String eventId = submit("stale", "stale-1", "{}", 202).get("id").asString();
        Instant now = Instant.now();
        Duration shortLease = Duration.ofMillis(50);
        var old = store.claim(now, shortLease);
        Instant expired = now.plusMillis(60);

        assertFalse(store.finish(old, "DELIVERED", 204, false, expired, Duration.ZERO));
        assertTrue(store.finish(old, "LEASE_EXPIRED", null, true, expired, Duration.ZERO));
        var fresh = store.claim(expired, Duration.ofSeconds(3));
        assertEquals(eventId, fresh.id());
        assertEquals(2, fresh.attempt());
        assertFalse(store.finish(old, "HTTP_ERROR", 500, true, expired.plusMillis(1), Duration.ZERO));
        assertTrue(store.finish(fresh, "DELIVERED", 204, false, expired.plusMillis(2), Duration.ZERO));
        assertFalse(store.finish(old, "HTTP_ERROR", 500, true, expired.plusMillis(3), Duration.ZERO));

        var detail = detail(eventId);
        assertEquals("DELIVERED", detail.at("/event/state").asString());
        assertEquals(List.of("LEASE_EXPIRED", "DELIVERED"), outcomes(detail));
        assertEquals(204, detail.at("/history/1/httpStatus").asInt());
    }

    @Test
    void responsePreviewIsByteBoundedAndOmitsResponseHeaders() throws Exception {
        restart(1);
        configure("preview", "/large", 2);
        String id = submit("preview", "preview-1", "{}", 202).get("id").asString();
        var delivered = awaitState(id, "DELIVERED");
        assertEquals(200, delivered.at("/history/0/httpStatus").asInt());
        var preview = delivered.at("/history/0/response");
        assertEquals(ResponsePreview.MAX_BYTES, preview.get("body").asString().getBytes(StandardCharsets.UTF_8).length);
        assertEquals("application/json", preview.get("contentType").asString());
        assertTrue(preview.get("truncated").asBoolean());
        assertFalse(delivered.toString().contains("synthetic-response-token"));
    }

    @Test
    void operatorsCanFilterStoredEventsAndCrossOriginMutationsAreBlocked() throws Exception {
        String origin = "http://127.0.0.1:" + port;
        String configuration = "{\"maxAttempts\":3}";
        send("PUT", "/api/endpoints/ops", configuration,
                Map.of("Origin", "http://127.0.0.1:1", "Content-Type", "application/json",
                        "X-Webhook-Inbox-Client", "1"), 403);
        send("PUT", "/api/endpoints/ops", configuration,
                Map.of("Origin", origin, "Content-Type", "application/json"), 403);
        send("PUT", "/api/endpoints/ops", configuration,
                Map.of("Origin", origin, "Content-Type", "application/json", "X-Webhook-Inbox-Client", "1"), 200);

        submit("ops", "invoice+123", "{}", 202);
        submit("ops", "other", "{}", 202);
        var matching = send("GET", "/api/endpoints/ops/events?q=invoice%2B&state=CAPTURED", null, Map.of(), 200);
        assertEquals(1, matching.size());
        assertEquals("invoice+123", matching.get(0).get("externalId").asString());
        assertTrue(send("GET", "/api/endpoints/ops/events?state=DELIVERED", null, Map.of(), 200).isEmpty());
        assertEquals("ops", send("GET", "/api/endpoints", null, Map.of(), 200).get(0).get("name").asString());
    }

    @Test
    void ingestionRateLimitReturnsRetryAfterWithoutCreatingExtraEvents() throws Exception {
        app.close();
        app = null;
        startApp(0, "--inbox.ingestion-per-second=1", "--inbox.ingestion-burst=2");
        configure("rate", null, 2);
        submit("rate", "limit-1", "{}", 202);
        submit("rate", "limit-2", "{}", 202);
        var denied = request("POST", "/hooks/rate", HttpRequest.BodyPublishers.ofString("{}"),
                Map.of("Content-Type", "application/json"));
        assertEquals(429, denied.statusCode());
        assertEquals("1", denied.headers().firstValue("Retry-After").orElseThrow());
        assertEquals(2, store.inbox("rate", 50).size());
    }

    @Test
    void retentionExpiresTerminalPayloadsAndPreservesReplayAndActiveJobs() throws Exception {
        var mongo = app.getBean(com.mongodb.client.MongoClient.class);
        mongo.getDatabase("admin").runCommand(new Document("setParameter", 1).append("ttlMonitorSleepSecs", 1));
        var events = app.getBean(MongoTemplate.class).getCollection("events");

        configure("capture", null, 2);
        String captured = submit("capture", "terminal-retention", "{}", 202).get("id").asString();
        var terminal = store.event(captured);
        assertEquals(terminal.getDate("receivedAt").toInstant().plus(Duration.ofDays(30)),
                terminal.getDate("purgeAt").toInstant());

        configure("active", "/ok", 2);
        String active = submit("active", "active-retention", "{}", 202).get("id").asString();
        assertFalse(store.event(active).containsKey("purgeAt"));
        Instant now = Instant.now();
        var claim = store.claim(now, Duration.ofSeconds(5));
        assertEquals(active, claim.id());
        assertFalse(store.event(active).containsKey("purgeAt"));
        assertTrue(store.finish(claim, "HTTP_ERROR", 400, false, now, Duration.ZERO));
        assertNotNull(store.event(active).getDate("purgeAt"));

        assertNotNull(store.replay(active, now.plusSeconds(1)));
        assertFalse(store.event(active).containsKey("purgeAt"));

        events.updateOne(eq("_id", captured), set("purgeAt", Date.from(Instant.now().minusSeconds(1))));
        Instant deadline = Instant.now().plusSeconds(8);
        while (store.event(captured) != null && Instant.now().isBefore(deadline)) {
            Thread.sleep(100);
        }
        assertNull(store.event(captured));
        assertEquals(InboxStore.QUEUED, store.event(active).getString("state"));
    }

    @Test
    void legacyTerminalEventsReceiveTheConfiguredRetentionWindowOnUpgrade() throws Exception {
        Instant known = Instant.now();
        var events = app.getBean(MongoTemplate.class).getCollection("events");
        events.insertOne(new Document("_id", "legacy-terminal")
                .append("state", InboxStore.DELIVERED).append("receivedAt", Date.from(known.minus(Duration.ofDays(90)))));
        events.insertOne(new Document("_id", "legacy-queued").append("state", InboxStore.QUEUED));
        app.close();
        app = null;
        startApp(0, "--inbox.retention=2d");
        assertFalse(store.event("legacy-terminal").getDate("purgeAt").toInstant().isBefore(known.plus(Duration.ofDays(2))));
        assertFalse(store.event("legacy-queued").containsKey("purgeAt"));
    }

    private Path writeSecret(String endpoint, String content) throws Exception {
        Path file = Files.createFile(secretDirectory.resolve(endpoint),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.writeString(file, content + "\n");
    }

    private static Map<String, String> standardHeaders(String id, long timestamp, byte[] key, String body)
            throws Exception {
        String signature = Base64.getEncoder().encodeToString(sign(key, id + "." + timestamp + "." + body));
        return Map.of("Content-Type", "application/json", "webhook-id", id,
                "webhook-timestamp", Long.toString(timestamp), "webhook-signature", "v1,AAAA v1," + signature);
    }

    private static byte[] sign(byte[] key, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
    }

    private void startApp(int workers, String... extra) {
        String[] arguments = {
                "--server.port=0",
                "--spring.main.banner-mode=off",
                "--logging.level.root=WARN",
                "--spring.mongodb.uri=" + MONGO.getConnectionString() + "/" + database
                        + "?serverSelectionTimeoutMS=1000&timeoutMS=1500",
                "--inbox.workers=" + workers,
                "--inbox.local-destination-ports=" + destination.port(),
                "--inbox.request-timeout=800ms",
                "--inbox.lease=4s",
                "--inbox.poll-interval=25ms",
                "--inbox.initial-backoff=200ms",
                "--inbox.max-backoff=1s",
                "--inbox.max-body-bytes=1024",
                "--inbox.signing-secret-dir=" + secretDirectory};
        app = new SpringApplicationBuilder(WebhookInboxApplication.class)
                .run(Stream.concat(Stream.of(arguments), Stream.of(extra)).toArray(String[]::new));
        store = app.getBean(InboxStore.class);
        port = ((WebServerApplicationContext) app).getWebServer().getPort();
    }

    private void restart(int workers) {
        app.close();
        app = null;
        startApp(workers);
    }

    private void configure(String name, String path, int maxAttempts) throws Exception {
        var config = new Document("maxAttempts", maxAttempts);
        if (path != null) {
            config.append("destination", destination.url(path));
        }
        send("PUT", "/api/endpoints/" + name, config.toJson(), Map.of("Content-Type", "application/json"), 200);
    }

    private JsonNode submit(String name, String providerId, String payload, int status) throws Exception {
        return send("POST", "/hooks/" + name, payload,
                Map.of("Content-Type", "application/json", "X-Webhook-Event-Id", providerId), status);
    }

    private JsonNode detail(String id) throws Exception {
        return send("GET", "/api/events/" + id, null, Map.of(), 200);
    }

    private JsonNode awaitState(String id, String state) throws Exception {
        Instant deadline = Instant.now().plusSeconds(12);
        JsonNode result;
        do {
            result = detail(id);
            if (state.equals(result.at("/event/state").asString())) {
                return result;
            }
            Thread.sleep(25);
        } while (Instant.now().isBefore(deadline));
        throw new AssertionError("Expected state " + state + ", last response " + result);
    }

    private static List<String> outcomes(JsonNode detail) {
        return detail.get("history").values().stream().map(attempt -> attempt.get("outcome").asString()).toList();
    }

    private JsonNode send(String method, String path, String payload, Map<String, String> headers, int status)
            throws Exception {
        var body = payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(payload);
        var response = request(method, path, body, headers);
        assertEquals(status, response.statusCode(), response.body());
        return response.body().isEmpty() ? null : JSON.readTree(response.body());
    }

    private HttpResponse<String> request(String method, String path, HttpRequest.BodyPublisher payload,
                                         Map<String, String> headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(8)).method(method, payload);
        headers.forEach(builder::header);
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
