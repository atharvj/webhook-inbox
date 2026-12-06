package dev.webhookinbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Test;

class DeliveryPolicyTest {

    @Test
    void permitsOnlyExplicitLiteralLoopbackPorts() {
        var policy = new DestinationPolicy(settings());
        assertEquals(9090, policy.validate("http://127.0.0.1:9090/events").getPort());
        for (String invalid : new String[]{
                "http://127.0.0.1:8080/events", "http://localhost:9090/events",
                "http://2130706433:9090/events", "http://[::1]:9090/events",
                "http://127.0.0.1:09090/events", "http://127.000.000.001:9090/events",
                "http://127%2e0%2e0%2e1:9090/events", "http://127.0.0.1.:9090/events",
                "http://user:password@127.0.0.1:9090/events", "http://127.0.0.1:9090/events?token=secret",
                "http://127.0.0.1:9090/events#fragment", "https://127.0.0.1:9090/events",
                "http://169.254.169.254:9090/events", "file:///etc/passwd"}) {
            assertThrows(IllegalArgumentException.class, () -> policy.validate(invalid), invalid);
        }
    }

    @Test
    void retryDelayGrowsExponentiallyWithBoundedJitter() {
        var settings = settings();
        var worker = new DeliveryWorkers(null, new DestinationPolicy(settings), settings, null);
        try {
            for (int sample = 0; sample < 50; sample++) {
                checkRange(worker.backoff(1), 50, 100);
                checkRange(worker.backoff(2), 100, 200);
                checkRange(worker.backoff(3), 175, 350);
                checkRange(worker.backoff(20), 175, 350);
            }
        } finally {
            worker.stop();
        }
    }

    private static void checkRange(Duration delay, long min, long max) {
        assertTrue(delay.toMillis() >= min && delay.toMillis() <= max, delay.toString());
    }

    private static InboxSettings settings() {
        return new InboxSettings(0, 1024, 5, Duration.ofMillis(50), Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofMillis(100), Duration.ofMillis(350), Duration.ofDays(30), Set.of(9090));
    }
}
