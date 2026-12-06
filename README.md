# Webhook Inbox

Webhook Inbox is a local-first workbench for capturing and debugging JSON webhooks. Create an endpoint, inspect the original request, follow delivery attempts live, and replay failed deliveries. It uses Spring Boot, MongoDB, and React.

[![Desktop inbox showing two failed attempts followed by successful delivery](docs/screenshots/desktop.png)](docs/screenshots/desktop.png)

[Mobile screenshot](docs/screenshots/mobile.png)

## Run locally

Use Java 21, Node.js 24, and Docker with Compose. Build the frontend first so Maven packages it into the same application as the API.

```sh
docker compose up -d --wait mongo
npm --prefix frontend ci
npm --prefix frontend run build
./mvnw -B -ntp package -DskipTests
java -jar target/webhook-inbox-1.0.0.jar
```

Open [127.0.0.1:8080](http://127.0.0.1:8080) and select **Run synthetic demo**. The demo uses the real queue to show a successful delivery, temporary failures followed by automatic recovery, and an exhausted event that succeeds on manual replay.

To send your own request, create a `payments-dev` endpoint in the UI.

```sh
curl -fsS http://127.0.0.1:8080/hooks/payments-dev \
  -H 'Content-Type: application/json' \
  -H 'X-Webhook-Event-Id: demo-1' \
  -H 'X-Webhook-Event-Type: payment.succeeded' \
  -d '{"synthetic":true,"amount":1250}'
```

For local forwarding, start the bundled HTTP fixture with `java src/test/java/dev/webhookinbox/TestDestination.java 9090`. Start Webhook Inbox with `--inbox.local-destination-ports=9090`, then set the endpoint destination to `http://127.0.0.1:9090/retry` or `/ok`. The allowlist accepts only explicit ports on the literal `127.0.0.1` address. Redirects, proxies, URL credentials, query strings, and fragments are disabled.

## Signed inputs

Set `--inbox.signing-secret-dir=/path/to/keys` and save each provider secret in a regular file named after its endpoint, with permissions `0600` on macOS or Linux. Enable the corresponding scheme in the endpoint settings. The app reads keys from disk and keeps them out of MongoDB, operator API responses, and logs. Use a key with at least 16 bytes after decoding.

- **Standard Webhooks** verifies HMAC over the signed message ID, timestamp, and original body. Use the provider’s `whsec_` key. The timestamp window is five minutes in either direction, and the signed ID deduplicates deliveries in MongoDB. [Standard Webhooks specification](https://github.com/standard-webhooks/standard-webhooks/blob/main/spec/standard-webhooks.md)
- **GitHub HMAC** verifies `X-Hub-Signature-256` over the original body. GitHub signs only the body. The inbox deduplicates identical signed bodies even when the delivery ID changes, so identical legitimate bodies also coalesce. [GitHub signature documentation](https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries)

Webhook bodies default to 256 KiB. The process-wide ingestion limiter defaults to 80 requests per second with a 160-request burst. The inbox stores selected request headers, response status and timing, and up to 8 KiB of UTF-8 JSON or plain-text response. The operator API checks the browser origin. Payloads and response previews can contain sensitive data, so keep the app and database on loopback.

Captured and terminal events expire after 30 days by default. Set `--inbox.retention=14d` to change the window for new captures and completions. MongoDB deletes expired data in the background. Queued and running jobs stay until they finish, and deletion also ends receipt deduplication for the expired event.

## Delivery and replay

Events and jobs share a journaled MongoDB document. A worker claims a job atomically. Completion requires its current lease token and an unexpired lease. Recovery records an expired lease as an attempt with an unknown outcome. HTTP 408, 429 and 5xx, timeouts, and network errors trigger jittered exponential backoff until the attempt budget is exhausted. Other non-2xx responses go directly to dead letter.

Delivery has at-least-once semantics. A destination can receive a request before the worker loses its lease or fails to record success. A dead-letter replay starts a new run with a fresh attempt budget and the original payload, destination, and `Idempotency-Key`. Destinations can use that key to suppress duplicate side effects.

## Verify

```sh
docker compose up -d --wait mongo
npm --prefix frontend ci
npm --prefix frontend run build
./mvnw -B -ntp verify
npm --prefix frontend exec -- playwright install --only-shell chromium
npm --prefix frontend test
```

Set `INBOX_SCREENSHOTS_DIR="$PWD/docs/screenshots"` for the Playwright command to recapture the screenshots.

JUnit starts real MongoDB through Testcontainers. Playwright runs the packaged app against local MongoDB and exercises ingestion, inspection, retries, replay, and security from Chromium. GitHub Actions also scans the resolved Maven and npm dependencies. [CI workflow](.github/workflows/ci.yml)
