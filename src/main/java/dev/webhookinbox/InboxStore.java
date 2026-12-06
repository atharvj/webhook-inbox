package dev.webhookinbox;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Filters.regex;
import static com.mongodb.client.model.Filters.type;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Indexes.compoundIndex;
import static com.mongodb.client.model.Indexes.descending;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.inc;
import static com.mongodb.client.model.Updates.pushEach;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Updates.setOnInsert;
import static com.mongodb.client.model.Updates.unset;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.PushOptions;
import com.mongodb.client.model.ReturnDocument;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

@Component
class InboxStore {

    static final String CAPTURED = "CAPTURED";
    static final String QUEUED = "QUEUED";
    static final String RUNNING = "RUNNING";
    static final String DELIVERED = "DELIVERED";
    static final String DEAD_LETTER = "DEAD_LETTER";

    private static final Bson DUE_ORDER = ascending("availableAt", "_id");
    private static final FindOneAndUpdateOptions RETURN_UPDATED =
            new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER);
    private static final WriteConcern DURABLE = WriteConcern.MAJORITY.withJournal(true);

    private final MongoCollection<Document> events;
    private final MongoCollection<Document> endpoints;
    private final Duration retention;

    InboxStore(MongoTemplate mongo, InboxSettings settings) {
        retention = settings.retention();
        events = mongo.getCollection("events").withWriteConcern(DURABLE);
        endpoints = mongo.getCollection("endpoints").withWriteConcern(DURABLE);
        events.createIndex(ascending("state", "availableAt", "_id"),
                new IndexOptions().name("delivery_due"));
        events.createIndex(ascending("endpoint", "externalId"), new IndexOptions()
                .name("endpoint_event_id").unique(true).partialFilterExpression(type("externalId", BsonType.STRING)));
        events.createIndex(ascending("endpoint", "signedKey"), new IndexOptions()
                .name("endpoint_signed_key").unique(true).partialFilterExpression(type("signedKey", BsonType.STRING)));
        events.createIndex(compoundIndex(ascending("endpoint"), descending("receivedAt", "_id")),
                new IndexOptions().name("endpoint_inbox"));
        // Give terminal events created before retention was introduced a full retention window.
        events.updateMany(and(in("state", CAPTURED, DELIVERED, DEAD_LETTER), exists("purgeAt", false)),
                set("purgeAt", date(Instant.now().plus(retention))));
        events.createIndex(ascending("purgeAt"), new IndexOptions().name("event_retention")
                .expireAfter(0L, TimeUnit.SECONDS));
    }

    Document endpoint(String name) {
        return endpoints.find(eq("_id", name)).first();
    }

    List<Document> endpoints() {
        return endpoints.find().sort(ascending("_id")).into(new ArrayList<>());
    }

    Document configure(String name, String destination, int maxAttempts) {
        return configure(name, destination, maxAttempts, null);
    }

    Document configure(String name, String destination, int maxAttempts, WebhookSignatures.Scheme signingScheme) {
        List<Bson> changes = new ArrayList<>();
        changes.add(set("maxAttempts", maxAttempts));
        changes.add(destination == null ? unset("destination") : set("destination", destination));
        changes.add(setOnInsert("createdAt", date(Instant.now())));
        if (signingScheme != null) {
            changes.add(set("signingScheme", signingScheme.name()));
        }
        return endpoints.findOneAndUpdate(eq("_id", name), combine(changes),
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
    }

    Receipt capture(Document endpoint, String externalId, String eventType, String contentType,
                    byte[] payload, Map<String, List<String>> headers, Instant now) {
        return capture(endpoint, externalId, null, eventType, contentType, payload, headers, now);
    }

    Receipt capture(Document endpoint, String externalId, WebhookSignatures.Identity signed, String eventType,
                    String contentType, byte[] payload, Map<String, List<String>> headers, Instant now) {
        String endpointName = endpoint.getString("_id");
        String identityField = signed == null ? "externalId" : "signedKey";
        String identityValue = signed == null ? externalId : signed.replayKey();
        String destination = endpoint.getString("destination");
        String id = UUID.randomUUID().toString();
        String state = destination == null ? CAPTURED : QUEUED;
        Document event = new Document("_id", id)
                .append("endpoint", endpointName)
                .append("eventType", eventType)
                .append("receivedAt", date(now))
                .append("contentType", contentType)
                .append("payload", new Binary(payload))
                .append("headers", new Document(Map.copyOf(headers)))
                .append("maxAttempts", endpoint.getInteger("maxAttempts"))
                .append("state", state)
                .append("run", 1)
                .append("attempt", 0);
        if (identityValue != null) {
            event.append(identityField, identityValue);
        }
        if (signed != null) {
            event.append("sourceEventId", signed.sourceId());
        }
        if (destination != null) {
            event.append("destination", destination).append("availableAt", date(now));
        } else {
            event.append("purgeAt", date(now.plus(retention)));
        }
        try {
            events.insertOne(event);
            return new Receipt(id, state, false, false);
        } catch (MongoWriteException failure) {
            if (identityValue == null || failure.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                throw failure;
            }
            Bson identity = and(eq("endpoint", endpointName), eq(identityField, identityValue));
            // A concurrent insert can be visible before its journaled write is acknowledged.
            // Wait for an acknowledged write on the same document before accepting a duplicate.
            Document existing = events.findOneAndUpdate(and(identity, eq("payload", new Binary(payload))),
                    inc("duplicateReceipts", 1L),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
                            .projection(include("state")));
            if (existing != null) {
                return new Receipt(existing.getString("_id"), existing.getString("state"), true, false);
            }
            Document conflict = events.find(identity).projection(include("state")).first();
            if (conflict == null) {
                throw failure;
            }
            return new Receipt(conflict.getString("_id"), conflict.getString("state"), true, true);
        }
    }

    Document event(String id) {
        return events.find(eq("_id", id)).first();
    }

    List<Document> inbox(String endpoint, int limit) {
        return inbox(endpoint, limit, null, null, null);
    }

    List<Document> inbox(String endpoint, int limit, String query, String state, Instant since) {
        List<Bson> filters = new ArrayList<>();
        filters.add(eq("endpoint", endpoint));
        if (state != null && !state.isBlank()) {
            filters.add(eq("state", state));
        }
        if (since != null) {
            filters.add(gte("receivedAt", date(since)));
        }
        if (query != null && !query.isBlank()) {
            var literal = Pattern.compile(Pattern.quote(query.strip()), Pattern.CASE_INSENSITIVE);
            filters.add(or(regex("eventType", literal), regex("externalId", literal),
                    regex("sourceEventId", literal), regex("_id", literal)));
        }
        return events.find(and(filters))
                .projection(include("endpoint", "externalId", "sourceEventId", "eventType",
                        "receivedAt", "state", "attempt", "run"))
                .sort(descending("receivedAt", "_id")).limit(limit).into(new ArrayList<>());
    }

    Claim claim(Instant now, Duration lease) {
        Document job = events.findOneAndUpdate(due(QUEUED, now), combine(
                        set("state", RUNNING), set("token", UUID.randomUUID().toString()),
                        set("startedAt", date(now)), set("availableAt", date(now.plus(lease))), inc("attempt", 1)),
                new FindOneAndUpdateOptions().sort(DUE_ORDER).returnDocument(ReturnDocument.AFTER)
                        .projection(include("token", "run", "attempt", "startedAt", "availableAt",
                                "maxAttempts", "endpoint", "eventType", "destination", "payload", "contentType")));
        return job == null ? null : Claim.from(job);
    }

    List<Claim> expired(Instant now) {
        List<Claim> result = new ArrayList<>();
        events.find(due(RUNNING, now)).projection(include("token", "run", "attempt", "startedAt",
                "availableAt", "maxAttempts")).sort(DUE_ORDER).limit(32)
                .forEach(job -> result.add(Claim.from(job)));
        return result;
    }

    boolean owns(Claim claim, Instant now) {
        return events.find(and(owner(claim), gt("availableAt", date(now))))
                .projection(include("_id")).first() != null;
    }

    boolean finish(Claim claim, String outcome, Integer httpStatus, boolean retryable,
                   Instant now, Duration delay) {
        return finish(claim, outcome, httpStatus, retryable, now, delay, null);
    }

    boolean finish(Claim claim, String outcome, Integer httpStatus, boolean retryable,
                   Instant now, Duration delay, ResponsePreview preview) {
        String state;
        Date availableAt = null;
        if ("DELIVERED".equals(outcome)) {
            state = DELIVERED;
        } else if (retryable && claim.attempt() < claim.maxAttempts()) {
            state = QUEUED;
            availableAt = date(now.plus(delay));
        } else {
            state = DEAD_LETTER;
        }

        Document entry = new Document("run", claim.run())
                .append("attempt", claim.attempt())
                .append("startedAt", date(claim.startedAt()))
                .append("finishedAt", date(now))
                .append("outcome", outcome);
        if (httpStatus != null) {
            entry.append("httpStatus", httpStatus);
        }

        if (preview != null) {
            entry.append("response", new Document("contentType", preview.contentType())
                    .append("body", preview.body()).append("truncated", preview.truncated()));
        }

        Bson leaseCondition = "LEASE_EXPIRED".equals(outcome)
                ? lte("availableAt", date(now)) : gt("availableAt", date(now));
        Bson match = and(owner(claim), leaseCondition);
        Bson changes = combine(set("state", state), unset("token"), unset("startedAt"),
                availableAt == null ? unset("availableAt") : set("availableAt", availableAt),
                availableAt == null ? set("purgeAt", date(now.plus(retention))) : unset("purgeAt"),
                pushEach("history", List.of(entry), new PushOptions().slice(-100)));
        return events.updateOne(match, changes).getModifiedCount() == 1;
    }

    Document replay(String id, Instant now) {
        return events.findOneAndUpdate(
                and(eq("_id", id), eq("state", DEAD_LETTER), gt("purgeAt", date(now))),
                combine(set("state", QUEUED), set("availableAt", date(now)), unset("purgeAt"),
                        set("attempt", 0), inc("run", 1)), RETURN_UPDATED);
    }

    private static Bson due(String state, Instant now) {
        return and(eq("state", state), lte("availableAt", date(now)));
    }

    private static Bson owner(Claim claim) {
        return and(eq("_id", claim.id()), eq("state", RUNNING), eq("token", claim.token()));
    }

    private static Date date(Instant time) {
        return Date.from(time);
    }

    record Receipt(String id, String state, boolean duplicate, boolean conflict) {}

    record Claim(String id, String token, int run, int attempt, int maxAttempts, Instant startedAt,
                 Instant leaseUntil, String endpoint, String eventType, String destination,
                 Binary payload, String contentType) {

        static Claim from(Document job) {
            return new Claim(job.getString("_id"), job.getString("token"), job.getInteger("run"),
                    job.getInteger("attempt"), job.getInteger("maxAttempts"),
                    job.getDate("startedAt").toInstant(), job.getDate("availableAt").toInstant(),
                    job.getString("endpoint"), job.getString("eventType"), job.getString("destination"),
                    job.get("payload", Binary.class), job.getString("contentType"));
        }
    }
}
