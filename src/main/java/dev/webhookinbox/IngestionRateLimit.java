package dev.webhookinbox;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class IngestionRateLimit {

    private final int rate;
    private final int burst;
    private long lastRefill = System.nanoTime();
    private double tokens;

    IngestionRateLimit(@Value("${inbox.ingestion-per-second:80}") int rate,
                       @Value("${inbox.ingestion-burst:160}") int burst) {
        if (rate < 1 || burst < 1) {
            throw new IllegalArgumentException("Ingestion rate and burst must be positive");
        }
        this.rate = rate;
        this.burst = burst;
        tokens = burst;
    }

    synchronized boolean take() {
        long now = System.nanoTime();
        tokens = Math.min(burst, tokens + (now - lastRefill) * (rate / 1_000_000_000.0));
        lastRefill = now;
        if (tokens < 1) {
            return false;
        }
        tokens--;
        return true;
    }
}
