package dev.webhookinbox;

import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
class DeliveryWorkers {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeliveryWorkers.class);
    private final InboxStore store;
    private final DestinationPolicy destinations;
    private final InboxSettings settings;
    private final DemoEndpoints demo;
    private final HttpClient http;
    private final ScheduledExecutorService executor;
    private final AtomicLong nextFailureLog = new AtomicLong();

    DeliveryWorkers(InboxStore store, DestinationPolicy destinations, InboxSettings settings, DemoEndpoints demo) {
        this.store = store;
        this.destinations = destinations;
        this.settings = settings;
        this.demo = demo;
        http = HttpClient.newBuilder().connectTimeout(settings.requestTimeout())
                .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1).build();
        executor = Executors.newScheduledThreadPool(settings.workers() + 1,
                Thread.ofPlatform().name("delivery-", 1).factory());
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (settings.workers() == 0) {
            return;
        }
        long pollMillis = settings.pollInterval().toMillis();
        for (int worker = 0; worker < settings.workers(); worker++) {
            executor.scheduleWithFixedDelay(this::drain, 0, pollMillis, TimeUnit.MILLISECONDS);
        }
        executor.scheduleWithFixedDelay(this::recoverSafely, 0, pollMillis, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        http.shutdownNow();
    }

    private void drain() {
        try {
            while (!Thread.currentThread().isInterrupted() && deliverNext()) {
                // Each worker claims only when ready to send its next request.
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            logFailure(failure);
        }
    }

    private void recoverSafely() {
        try {
            recover();
        } catch (RuntimeException failure) {
            logFailure(failure);
        }
    }

    private void logFailure(RuntimeException failure) {
        long now = System.currentTimeMillis();
        long next = nextFailureLog.get();
        if (now >= next && nextFailureLog.compareAndSet(next, now + 5000)) {
            LOGGER.warn("Delivery cycle failed ({}). The worker will poll again.", failure.getClass().getSimpleName());
        }
    }

    boolean deliverNext() throws InterruptedException {
        InboxStore.Claim claim = store.claim(Instant.now(), settings.lease());
        if (claim == null) {
            return false;
        }
        if (store.owns(claim, Instant.now())
                && Instant.now().plus(settings.requestTimeout()).isBefore(claim.leaseUntil())) {
            Result result = forward(claim);
            store.finish(claim, result.outcome(), result.status(), result.retryable(),
                    Instant.now(), backoff(claim.attempt()), result.preview());
        }
        return true;
    }

    void recover() {
        Instant now = Instant.now();
        for (InboxStore.Claim claim : store.expired(now)) {
            store.finish(claim, "LEASE_EXPIRED", null, true, now, backoff(claim.attempt()));
        }
    }

    Duration backoff(int attempt) {
        long cap = Math.min(settings.maxBackoff().toMillis(),
                settings.initialBackoff().toMillis() * (1L << (attempt - 1)));
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong((cap + 1) / 2, cap + 1));
    }

    Result forward(InboxStore.Claim claim) throws InterruptedException {
        HttpRequest.Builder route;
        try {
            route = demo.routes(claim) ? demo.request(claim)
                    : HttpRequest.newBuilder(destinations.validate(claim.destination()));
        } catch (IllegalArgumentException rejected) {
            return new Result("DESTINATION_NOT_ALLOWED", null, false, null);
        }
        HttpRequest request = route.timeout(settings.requestTimeout())
                .header("Content-Type", claim.contentType())
                .header("Idempotency-Key", claim.id())
                .header("X-Webhook-Inbox-Event-Id", claim.id())
                .POST(HttpRequest.BodyPublishers.ofByteArray(claim.payload().getData()))
                .build();

        var response = http.sendAsync(request, ResponsePreview::subscriber);
        try {
            HttpResponse<ResponsePreview> received =
                    response.get(settings.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            int status = received.statusCode();
            if (status >= 200 && status < 300) {
                return new Result(InboxStore.DELIVERED, status, false, received.body());
            }
            boolean retryable = status == 408 || status == 429 || (status >= 500 && status < 600);
            return new Result("HTTP_ERROR", status, retryable, received.body());
        } catch (TimeoutException timeout) {
            response.cancel(true);
            return new Result("TIMEOUT", null, true, null);
        } catch (ExecutionException failure) {
            String outcome = failure.getCause() instanceof HttpTimeoutException ? "TIMEOUT" : "NETWORK_ERROR";
            return new Result(outcome, null, true, null);
        } catch (InterruptedException interrupted) {
            response.cancel(true);
            throw interrupted;
        }
    }

    record Result(String outcome, Integer status, boolean retryable, ResponsePreview preview) {}
}
