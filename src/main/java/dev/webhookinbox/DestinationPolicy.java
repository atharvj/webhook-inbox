package dev.webhookinbox;

import java.net.URI;

import org.springframework.stereotype.Component;

@Component
class DestinationPolicy {

    private final InboxSettings settings;

    DestinationPolicy(InboxSettings settings) {
        this.settings = settings;
    }

    URI validate(String value) {
        if (value.length() > 2048) {
            throw new IllegalArgumentException("Destination URL is too long");
        }
        URI uri = URI.create(value);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getRawQuery() != null
                || !settings.localDestinationPorts().contains(uri.getPort())
                || !("127.0.0.1:" + uri.getPort()).equals(uri.getRawAuthority())) {
            throw new IllegalArgumentException("Destination must use 127.0.0.1 and an operator-allowed HTTP port, without credentials, query or fragment");
        }
        return uri;
    }
}
