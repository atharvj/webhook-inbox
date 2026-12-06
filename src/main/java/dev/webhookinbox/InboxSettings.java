package dev.webhookinbox;

import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("inbox")
record InboxSettings(
        @DefaultValue("2") int workers,
        @DefaultValue("262144") int maxBodyBytes,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("100ms") Duration pollInterval,
        @DefaultValue("3s") Duration requestTimeout,
        @DefaultValue("15s") Duration lease,
        @DefaultValue("1s") Duration initialBackoff,
        @DefaultValue("1m") Duration maxBackoff,
        @DefaultValue("30d") Duration retention,
        @DefaultValue Set<Integer> localDestinationPorts) {

    InboxSettings {
        if (localDestinationPorts == null) {
            localDestinationPorts = Set.of();
        }
        if (workers < 0 || workers > 32 || maxBodyBytes < 1 || maxBodyBytes > 1_048_576
                || maxAttempts < 1 || maxAttempts > 20
                || pollInterval.toMillis() < 10 || requestTimeout.toMillis() < 1
                || requestTimeout.compareTo(Duration.ofSeconds(30)) > 0
                || lease.compareTo(requestTimeout.plusSeconds(2)) < 0
                || lease.compareTo(Duration.ofMinutes(5)) > 0
                || initialBackoff.toMillis() < 1 || maxBackoff.compareTo(initialBackoff) < 0
                || maxBackoff.compareTo(Duration.ofDays(1)) > 0
                || retention.compareTo(Duration.ofMinutes(1)) < 0 || retention.compareTo(Duration.ofDays(3650)) > 0
                || localDestinationPorts.stream().anyMatch(port -> port < 1 || port > 65535)) {
            throw new IllegalArgumentException("Invalid inbox settings");
        }
        localDestinationPorts = Set.copyOf(localDestinationPorts);
    }
}
