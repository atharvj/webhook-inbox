package dev.webhookinbox;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bson.Document;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
class DemoEndpoints {

    static final String ENDPOINT = "_demo";
    static final String DESTINATION = "demo:receiver";
    private static final String TOKEN_HEADER = "X-Inbox-Demo-Token";

    private final InboxStore store;
    private final ObjectMapper json;
    private final String token = UUID.randomUUID().toString();
    private volatile int port;

    DemoEndpoints(InboxStore store, ObjectMapper json) {
        this.store = store;
        this.json = json;
    }

    @EventListener
    void serverStarted(WebServerInitializedEvent event) {
        port = event.getWebServer().getPort();
    }

    boolean routes(InboxStore.Claim claim) {
        return ENDPOINT.equals(claim.endpoint()) && DESTINATION.equals(claim.destination());
    }

    HttpRequest.Builder request(InboxStore.Claim claim) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/_demo/receive"))
                .header(TOKEN_HEADER, token)
                .header("X-Inbox-Demo-Scenario", claim.eventType())
                .header("X-Inbox-Demo-Run", Integer.toString(claim.run()))
                .header("X-Inbox-Demo-Attempt", Integer.toString(claim.attempt()));
    }

    @PostMapping("/api/demo")
    DemoRun runDemo() {
        Document endpoint = store.configure(ENDPOINT, DESTINATION, 4, WebhookSignatures.Scheme.UNSIGNED);
        Instant time = Instant.now();
        insert(endpoint, "subscription.updated", "sub_demo_1901", "active", time, 4);
        insert(endpoint, "checkout.session.completed", "cs_demo_3840", "complete", time.plusMillis(1), 2);
        insert(endpoint, "payment.succeeded", "pay_demo_6405", "succeeded", time.plusMillis(2), 4);
        String event = insert(endpoint, "invoice.payment_succeeded", "in_demo_4802", "paid", time.plusMillis(3), 4);
        return new DemoRun(ENDPOINT, event);
    }

    @PostMapping(path = "/_demo/receive", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(TOKEN_HEADER) String receivedToken,
            @RequestHeader("X-Inbox-Demo-Scenario") String scenario,
            @RequestHeader("X-Inbox-Demo-Run") int run,
            @RequestHeader("X-Inbox-Demo-Attempt") int attempt) {
        if (!token.equals(receivedToken)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (run == 1 && "checkout.session.completed".equals(scenario)) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "checkout_handler_unavailable", "retryable", true));
        }
        if ("invoice.payment_succeeded".equals(scenario) && attempt <= 2) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "billing_worker_unavailable", "retryable", true));
        }
        return ResponseEntity.ok(Map.of("accepted", true, "attempt", attempt));
    }

    private String insert(Document endpoint, String type, String objectId, String status, Instant time, int attempts) {
        String providerId = "evt_demo_" + UUID.randomUUID().toString().substring(0, 8);
        Document body = new Document("id", providerId)
                .append("type", type)
                .append("created_at", time.toString())
                .append("livemode", false)
                .append("data", new Document("object", new Document("id", objectId)
                        .append("customer", "cus_demo_249")
                        .append("amount", 12500)
                        .append("currency", "usd")
                        .append("status", status)));
        var config = new Document(endpoint).append("maxAttempts", attempts);
        return store.capture(config, providerId, type, "application/json", json.writeValueAsBytes(body),
                Map.of("content-type", List.of("application/json"), "x-webhook-event-id", List.of(providerId),
                        "x-webhook-event-type", List.of(type), "user-agent", List.of("Webhook Inbox Demo/1.0")),
                time).id();
    }

    record DemoRun(String endpoint, String eventId) {}
}
