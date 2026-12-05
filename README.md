# Webhook Inbox

Webhook Inbox captures JSON webhooks locally and forwards them with persistent retries. Use the HTTP API to inspect the original request and its delivery history, or replay an event that exhausted its retries.

## Run locally

Install Java 21 and Docker with Compose. The Maven Wrapper downloads Maven on first use. The database and HTTP API bind to loopback.

```sh
docker compose up -d --wait mongo
./mvnw -B -ntp verify
```

Start the deterministic test destination in one terminal.

```sh
java src/test/java/dev/webhookinbox/TestDestination.java 9090
```

Run the built application in a second terminal. Forwarding is disabled until the operator explicitly allows a destination port.

```sh
java -jar target/webhook-inbox-0.1.0-SNAPSHOT.jar --inbox.local-destination-ports=9090
```

Configure an endpoint and send a synthetic event. The destination returns HTTP 500 twice and then HTTP 204 for each idempotency key.

```sh
curl -fsS -X PUT http://127.0.0.1:8080/api/endpoints/demo \
  -H 'Content-Type: application/json' \
  -d '{"destination":"http://127.0.0.1:9090/retry","maxAttempts":4}'

curl -fsS http://127.0.0.1:8080/hooks/demo \
  -H 'Content-Type: application/json' \
  -H 'X-Webhook-Event-Id: demo-1' \
  -H 'X-Webhook-Event-Type: payment.succeeded' \
  -d '{"synthetic":true,"amount":1250}'
```

Use the returned `id` as `EVENT_ID`. The detail response includes the original JSON text, selected request headers, the next scheduled attempt and the attempt history.

```sh
curl -fsS 'http://127.0.0.1:8080/api/endpoints/demo/events?limit=20'
curl -fsS "http://127.0.0.1:8080/api/events/$EVENT_ID"
curl -fsS -X POST "http://127.0.0.1:8080/api/events/$EVENT_ID/replay"
```

Replay requires a dead-letter event. Use `/fail` at the test destination for persistent HTTP 500s and `/timeout` for a destination that reads the request and then stays silent. Use a new event ID when repeating a demo. Set `destination` to `null` to capture without forwarding.

## Delivery behavior

- Each event and its job share one MongoDB document. Acceptance follows a journaled write. MongoDB stores the destination and retry budget for the entire delivery lifetime, including replays.
- Workers atomically claim due jobs and reserve an attempt with a unique lease token. Expired leases become failed attempts with an unknown outcome. A worker cannot overwrite a newer claim or a recovered job.
- HTTP 2xx completes delivery. Network errors, timeouts, HTTP 408, 429 and 5xx use exponential backoff with jitter. Other statuses and disallowed destinations go to the dead-letter state. The most recent 100 attempt records are kept across delivery runs.
- Retries have at-least-once delivery semantics and stop when the attempt budget is exhausted. A destination can process a request before the worker loses its connection or crashes. Every attempt and replay uses the same `Idempotency-Key`. Destinations should record that key atomically with their side effects. The worker lease coordinates MongoDB state and cannot fence external side effects.
- Upstream identifiers from `X-Webhook-Event-Id` or `X-GitHub-Delivery` are deduplicated per endpoint. A repeated identifier with identical bytes returns the existing event. Different bytes return HTTP 409. Without an identifier, each request creates an event.

## Local security and scope

Milestone 1 accepts UTF-8 JSON POST bodies up to 256 KiB by default and stores a small allowlist of headers. The outgoing request carries the raw payload, content type and generated event identifiers. The app uses explicitly allowed ports on literal `127.0.0.1` with redirects and proxies disabled. Keep the app local and use synthetic data, since raw request bodies and MongoDB storage can contain secrets.

The browser UI, signature verification, timestamp checks, rate limiting and comprehensive performance evaluation are later milestones. This backend exposes an API for terminal-based inspection and records response status and timing. Response bodies are discarded.

## Verify

`./mvnw -B -ntp verify` runs JUnit 5 unit tests and starts real MongoDB with Testcontainers. Integration tests cover concurrent claims, duplicates, recovery, timeouts, retry exhaustion, replay, database interruption and destination restrictions. They also compare documents examined with and without the queue index. The [CI workflow](.github/workflows/ci.yml) runs the tests and scans the resolved Maven dependencies.

One native ARM64 run with Java 21.0.2 and MongoDB 8.0.38 produced these test observations. The index check used 2,000 terminal documents and one due event. The timeout test configured an 800 ms deadline. These are local measurements of the test workload.

```text
Claim race: 24 contenders, 1 successful claim
Claim query: returned=1 natural_docs=2001 indexed_docs=1 indexed_keys=1
Retry: HTTP [500, 500, 204], retry gap ms [148, 227]
Accepted without response: timeout recorded in 803 ms
```

The packaged demo also recorded `/ok → DELIVERED [204]`, `/retry → DELIVERED [500, 500, 204]` and `/fail → DEAD_LETTER [500, 500]`.

The design focuses on the capture-and-inspect workflow in [Webhook.site](https://docs.webhook.site/) and [Hookdeck Inspect](https://hookdeck.com/docs/inspect), with a durable retry workflow informed by [Hookdeck](https://hookdeck.com/docs/retries) and [Svix](https://docs.svix.com/retries).
