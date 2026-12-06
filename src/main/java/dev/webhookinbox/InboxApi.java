package dev.webhookinbox;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.mongodb.MongoException;
import jakarta.servlet.http.HttpServletRequest;
import org.bson.Document;
import org.bson.types.Binary;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@RestController
class InboxApi {

    private static final List<String> INSPECTABLE_HEADERS = List.of(
            "content-type", "user-agent", "x-github-delivery", "x-github-event",
            "x-webhook-event-id", "x-webhook-event-type", "webhook-id", "webhook-timestamp");
    private static final Set<String> STATES = Set.of(
            InboxStore.CAPTURED, InboxStore.QUEUED, InboxStore.RUNNING, InboxStore.DELIVERED, InboxStore.DEAD_LETTER);

    private final InboxStore store;
    private final InboxSettings settings;
    private final DestinationPolicy destinations;
    private final ObjectReader json;
    private final ObjectReader endpointJson;
    private final WebhookSignatures signatures;
    private final IngestionRateLimit limiter;

    InboxApi(InboxStore store, InboxSettings settings, DestinationPolicy destinations, ObjectMapper json,
             WebhookSignatures signatures, IngestionRateLimit limiter) {
        this.store = store;
        this.settings = settings;
        this.destinations = destinations;
        this.json = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.endpointJson = json.readerFor(EndpointConfig.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.signatures = signatures;
        this.limiter = limiter;
    }

    @GetMapping("/api/endpoints")
    List<Endpoint> endpoints() {
        return store.endpoints().stream().map(InboxApi::endpointView).toList();
    }

    @PutMapping(path = "/api/endpoints/{name}", consumes = MediaType.APPLICATION_JSON_VALUE)
    Endpoint configure(@PathVariable String name, HttpServletRequest request) throws IOException {
        checkName(name);
        EndpointConfig config;
        try {
            config = endpointJson.readValue(readBytes(request, 4096));
        } catch (JacksonException invalid) {
            throw problem(HttpStatus.BAD_REQUEST, "Invalid endpoint configuration");
        }
        if (config == null) {
            throw problem(HttpStatus.BAD_REQUEST, "Invalid endpoint configuration");
        }
        String destination = config.destination();
        if (destination != null) {
            try {
                destination = destinations.validate(destination).toASCIIString();
            } catch (IllegalArgumentException invalid) {
                throw problem(HttpStatus.BAD_REQUEST, "Destination is not allowed");
            }
        }
        int maxAttempts = config.maxAttempts() == null ? settings.maxAttempts() : config.maxAttempts();
        if (maxAttempts < 1 || maxAttempts > 20) {
            throw problem(HttpStatus.BAD_REQUEST, "maxAttempts must be between 1 and 20");
        }
        var scheme = config.signingScheme();
        if (scheme != null) {
            signatures.checkConfigured(name, scheme);
        }
        return endpointView(store.configure(name, destination, maxAttempts, scheme));
    }

    @PostMapping("/hooks/{name}")
    ResponseEntity<Capture> capture(@PathVariable String name, HttpServletRequest request) throws IOException {
        if (!limiter.take()) {
            throw problem(HttpStatus.TOO_MANY_REQUESTS, "Webhook ingestion rate exceeded");
        }
        checkName(name);
        Document endpoint = store.endpoint(name);
        if (endpoint == null) {
            throw problem(HttpStatus.NOT_FOUND, "Endpoint not found");
        }
        Instant receivedAt = Instant.now();
        String contentType = jsonType(request);
        byte[] payload = readBytes(request, settings.maxBodyBytes());
        var signed = signatures.verify(name, signingScheme(endpoint), request, payload, receivedAt);
        validateJson(payload);
        String externalId = signed == null ? metadata(request, "X-Webhook-Event-Id", "X-GitHub-Delivery") : null;
        String eventType = metadata(request, "X-Webhook-Event-Type", "X-GitHub-Event");
        InboxStore.Receipt receipt = store.capture(endpoint, externalId, signed, eventType, contentType, payload,
                inspectableHeaders(request), receivedAt);
        if (receipt.conflict()) {
            throw problem(HttpStatus.CONFLICT, "Event identifier already exists with a different payload");
        }
        return ResponseEntity.status(receipt.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .body(new Capture(receipt.id(), receipt.state(), receipt.duplicate()));
    }

    @GetMapping("/api/endpoints/{name}/events")
    List<Summary> events(@PathVariable String name, @RequestParam(defaultValue = "50") int limit,
                         @RequestParam(required = false) String q, @RequestParam(required = false) String state,
                         @RequestParam(required = false) Instant since) {
        if (!DemoEndpoints.ENDPOINT.equals(name)) {
            checkName(name);
        }
        if (limit < 1 || limit > 100) {
            throw problem(HttpStatus.BAD_REQUEST, "limit must be between 1 and 100");
        }
        if (q != null && q.length() > 120) {
            throw problem(HttpStatus.BAD_REQUEST, "Search query is too long");
        }
        if (state != null && !STATES.contains(state)) {
            throw problem(HttpStatus.BAD_REQUEST, "Unknown delivery state");
        }
        return store.inbox(name, limit, q, state, since).stream().map(InboxApi::summary).toList();
    }

    @GetMapping("/api/events/{id}")
    Detail detail(@PathVariable String id) {
        Document event = getEvent(id);
        var payload = new String(event.get("payload", Binary.class).getData(), StandardCharsets.UTF_8);
        String state = event.getString("state");
        Instant availableAt = instant(event, "availableAt");
        return new Detail(summary(event), event.getString("contentType"), payload,
                event.get("headers", Document.class), event.getString("destination"),
                event.getInteger("maxAttempts"), instant(event, "startedAt"),
                InboxStore.QUEUED.equals(state) ? availableAt : null,
                InboxStore.RUNNING.equals(state) ? availableAt : null,
                event.getList("history", Document.class, List.of()).stream().map(InboxApi::attempt).toList());
    }

    @PostMapping("/api/events/{id}/replay")
    ResponseEntity<Summary> replay(@PathVariable String id) {
        Document replayed = store.replay(id, Instant.now());
        if (replayed == null) {
            getEvent(id);
            throw problem(HttpStatus.CONFLICT, "Only retained dead-letter events can be replayed");
        }
        return ResponseEntity.accepted().body(summary(replayed));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ProblemDetail> invalidRequest(ResponseStatusException error) {
        var response = ResponseEntity.status(error.getStatusCode());
        if (error.getStatusCode().equals(HttpStatus.TOO_MANY_REQUESTS)) {
            response.header("Retry-After", "1");
        }
        return response.body(error.getBody());
    }

    @ExceptionHandler({MongoException.class, DataAccessException.class})
    ResponseEntity<ProblemDetail> databaseUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "MongoDB is unavailable"));
    }

    private Document getEvent(String id) {
        Document event = store.event(id);
        if (event == null) {
            throw problem(HttpStatus.NOT_FOUND, "Event not found");
        }
        return event;
    }

    private static void checkName(String name) {
        if (!name.matches("[a-z0-9][a-z0-9_-]{0,63}")) {
            throw problem(HttpStatus.BAD_REQUEST, "Invalid endpoint name");
        }
    }

    private static String jsonType(HttpServletRequest request) {
        String encoding = request.getHeader("Content-Encoding");
        if (encoding != null && !"identity".equalsIgnoreCase(encoding)) {
            throw problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Compressed webhook bodies are not supported");
        }
        try {
            MediaType type = MediaType.parseMediaType(request.getContentType());
            String subtype = type.getSubtype().toLowerCase(Locale.ROOT);
            if (!"application".equalsIgnoreCase(type.getType()) || type.isWildcardSubtype()
                    || (!"json".equals(subtype) && !subtype.endsWith("+json"))
                    || (type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset()))) {
                throw problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected a UTF-8 JSON request");
            }
            return "application/" + subtype;
        } catch (IllegalArgumentException invalid) {
            throw problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Expected a UTF-8 JSON request");
        }
    }

    private static byte[] readBytes(HttpServletRequest request, int limit) throws IOException {
        if (request.getContentLengthLong() > limit) {
            throw problem(HttpStatus.CONTENT_TOO_LARGE, "Webhook body exceeds the configured limit");
        }
        byte[] payload = request.getInputStream().readNBytes(limit + 1);
        if (payload.length > limit) {
            throw problem(HttpStatus.CONTENT_TOO_LARGE, "Webhook body exceeds the configured limit");
        }
        return payload;
    }

    private void validateJson(byte[] payload) {
        try {
            String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            if (decoded.isBlank()) {
                throw problem(HttpStatus.BAD_REQUEST, "Expected a JSON value");
            }
            json.readValue(decoded);
        } catch (JacksonException | CharacterCodingException invalid) {
            throw problem(HttpStatus.BAD_REQUEST, "Invalid JSON payload");
        }
    }

    private static String metadata(HttpServletRequest request, String primary, String fallback) {
        String headerName = request.getHeader(primary) == null ? fallback : primary;
        List<String> values = Collections.list(request.getHeaders(headerName));
        if (values.isEmpty()) {
            return null;
        }
        String value = values.getFirst();
        if (values.size() != 1 || value.length() > 200 || value.isEmpty() || value.indexOf(',') >= 0
                || value.chars().anyMatch(character -> character < 33 || character > 126)) {
            throw problem(HttpStatus.BAD_REQUEST, "Invalid event metadata header");
        }
        return value;
    }

    private static Map<String, List<String>> inspectableHeaders(HttpServletRequest request) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (String name : INSPECTABLE_HEADERS) {
            List<String> values = Collections.list(request.getHeaders(name));
            if (!values.isEmpty()) {
                headers.put(name, values);
            }
        }
        return headers;
    }

    private static Endpoint endpointView(Document endpoint) {
        return new Endpoint(endpoint.getString("_id"), endpoint.getString("destination"),
                endpoint.getInteger("maxAttempts"), signingScheme(endpoint));
    }

    private static WebhookSignatures.Scheme signingScheme(Document endpoint) {
        return WebhookSignatures.Scheme.valueOf(endpoint.get("signingScheme", "UNSIGNED"));
    }

    private static Summary summary(Document event) {
        String sourceId = event.getString("sourceEventId");
        return new Summary(event.getString("_id"), event.getString("endpoint"),
                sourceId == null ? event.getString("externalId") : sourceId,
                event.getString("eventType"), instant(event, "receivedAt"), event.getString("state"),
                event.getInteger("run"), event.getInteger("attempt"));
    }

    private static Attempt attempt(Document entry) {
        var response = entry.get("response", Document.class);
        var preview = response == null ? null : new ResponsePreview(response.getString("contentType"),
                response.getString("body"), response.getBoolean("truncated"));
        return new Attempt(entry.getInteger("run"), entry.getInteger("attempt"), instant(entry, "startedAt"),
                instant(entry, "finishedAt"), entry.getString("outcome"), entry.getInteger("httpStatus"), preview);
    }

    private static Instant instant(Document document, String field) {
        var value = document.getDate(field);
        return value == null ? null : value.toInstant();
    }

    private static ResponseStatusException problem(HttpStatus status, String detail) {
        return new ResponseStatusException(status, detail);
    }

    record EndpointConfig(String destination, Integer maxAttempts, WebhookSignatures.Scheme signingScheme) {}
    record Endpoint(String name, String destination, int maxAttempts, WebhookSignatures.Scheme signingScheme) {}
    record Capture(String id, String state, boolean duplicate) {}
    record Summary(String id, String endpoint, String externalId, String eventType, Instant receivedAt,
                   String state, int run, int attempt) {}
    record Detail(Summary event, String contentType, String payload, Map<String, Object> headers, String destination,
                  int maxAttempts, Instant startedAt, Instant scheduledAt, Instant leaseUntil,
                  List<Attempt> history) {}
    record Attempt(int run, int attempt, Instant startedAt, Instant finishedAt, String outcome, Integer httpStatus, ResponsePreview response) {}
}
