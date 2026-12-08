# Webhook Inbox

Webhook Inbox captures JSON webhooks on your machine so you can inspect the original request, follow delivery attempts, and replay failed events.

[![Webhook Inbox showing two failed attempts followed by a successful delivery](docs/screenshots/desktop.png)](docs/screenshots/desktop.png)

[Mobile screenshot](docs/screenshots/mobile.png) · [v1.0.0 retry demonstration](https://github.com/atharvj/webhook-inbox/releases/download/v1.0.0/webhook-inbox-demo.mp4)

## Quick start

Install Java 21 and Docker with Compose. Download `webhook-inbox-1.0.0.jar` and `compose.yaml` into the same directory. [Download v1.0.0](https://github.com/atharvj/webhook-inbox/releases/tag/v1.0.0)

```sh
docker compose up -d --wait mongo
java -jar webhook-inbox-1.0.0.jar
```

Open [127.0.0.1:8080](http://127.0.0.1:8080) and run the synthetic demo from the app. The demo uses the real delivery queue, including retry recovery and a dead-letter event you can replay.

To send your own events, create a `payments-dev` endpoint in the UI and POST to its URL.

```sh
curl -fsS http://127.0.0.1:8080/hooks/payments-dev \
  -H 'Content-Type: application/json' \
  -H 'X-Webhook-Event-Id: demo-1' \
  -H 'X-Webhook-Event-Type: payment.succeeded' \
  -d '{"synthetic":true,"amount":1250}'
```

For local forwarding, start the app with `--inbox.local-destination-ports=9090`. Set the endpoint to a service such as `http://127.0.0.1:9090/events`. The allowlist requires a literal loopback address and an explicit port. Redirects, proxies, credentials, query strings, and fragments are disabled.

## Delivery and data

Delivery has at-least-once semantics. A receiver may process an event before the worker can record success. Network errors, timeouts, and HTTP 408, 429 and 5xx use bounded exponential backoff with jitter. When an event reaches dead letter, replay starts a new run with a fresh attempt budget and the original destination, payload, and `Idempotency-Key`.

MongoDB expires captured and terminal events after 30 days by default. Set `--inbox.retention=14d` to adjust the window for new captures and completions. Active jobs are retained until they finish. Deleting an event also ends deduplication for that event.

Request bodies default to 256 KiB. Ingestion defaults to 80 requests per second with a burst of 160. The inbox keeps selected request headers and up to 8 KiB of a UTF-8 JSON or text response. The operator API checks the browser origin. Payloads and response previews can contain sensitive data. Keep the app and database on loopback.

### Signed inputs

Set `--inbox.signing-secret-dir=/path/to/keys` and create an owner-only file named after each signed endpoint. On macOS and Linux, use permissions `0600`. Enable the signing scheme in endpoint settings. Keys stay on disk outside the inbox database.

- **Standard Webhooks** uses the provider’s `whsec_` key and verifies the signed message ID, timestamp, and original body. It accepts timestamps within five minutes of the local clock and deduplicates the signed ID while the event is retained. [Specification](https://github.com/standard-webhooks/standard-webhooks/blob/main/spec/standard-webhooks.md)
- **GitHub HMAC** verifies the original body. The timestamp and delivery ID are unauthenticated, which limits replay protection to deduplication. Identical verified bodies coalesce while retained, including distinct legitimate events with byte-identical bodies. [GitHub signature documentation](https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries)

## Build and verify

From a clean checkout with Node.js 24 and Java 21:

```sh
docker compose up -d --wait mongo
npm --prefix frontend ci
npm --prefix frontend run build
./mvnw -B -ntp verify
npm --prefix frontend exec -- playwright install --only-shell chromium
npm --prefix frontend test
```

The executable JAR is `target/webhook-inbox-1.0.0.jar`. JUnit starts MongoDB through Testcontainers. Playwright runs the packaged app and the deterministic receiver against Compose. [CI workflow](.github/workflows/ci.yml) · [Benchmark procedure and raw results](benchmarks/README.md)
