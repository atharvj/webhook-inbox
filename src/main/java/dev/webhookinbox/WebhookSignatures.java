package dev.webhookinbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class WebhookSignatures {

    enum Scheme { UNSIGNED, STANDARD, GITHUB }

    record Identity(String sourceId, String replayKey) {}

    private static final int DIGEST_BYTES = 32;
    private static final int TOLERANCE_SECONDS = 300;
    private static final HexFormat HEX = HexFormat.of();
    private final Path secretDirectory;

    WebhookSignatures(@Value("${inbox.signing-secret-dir:}") String directory) {
        secretDirectory = directory.isBlank() ? null : Path.of(directory).toAbsolutePath();
    }

    void checkConfigured(String endpoint, Scheme scheme) {
        if (scheme != Scheme.UNSIGNED) {
            try {
                signingKey(endpoint, scheme);
            } catch (IOException | IllegalArgumentException error) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Set up a valid owner-only signing secret file for this endpoint");
            }
        }
    }

    Identity verify(String endpoint, Scheme scheme, HttpServletRequest request, byte[] body, Instant now) {
        if (scheme == Scheme.UNSIGNED) {
            return null;
        }
        byte[] key;
        try {
            key = signingKey(endpoint, scheme);
        } catch (IOException | IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Endpoint signing secret is unavailable");
        }
        return switch (scheme) {
            case STANDARD -> standard(request, key, body, now);
            case GITHUB -> github(request, key, body);
            case UNSIGNED -> throw new IllegalStateException("Unsigned endpoint");
        };
    }

    private Identity standard(HttpServletRequest request, byte[] key, byte[] body, Instant now) {
        String id = requiredHeader(request, "webhook-id");
        String timestamp = requiredHeader(request, "webhook-timestamp");
        String[] signatures = requiredHeader(request, "webhook-signature").split(" +");
        if (!id.matches("[A-Za-z0-9_:@/-]{1,200}") || !timestamp.matches("[0-9]{1,12}")
                || signatures.length > 8) {
            throw invalid();
        }
        long stamp = Long.parseLong(timestamp);
        long age = now.getEpochSecond() - stamp;
        if (age < -TOLERANCE_SECONDS || age > TOLERANCE_SECONDS) {
            throw invalid();
        }
        byte[] prefix = (id + "." + timestamp + ".").getBytes(StandardCharsets.US_ASCII);
        byte[] expected = hmac(key, prefix, body);
        boolean match = false;
        for (String signature : signatures) {
            if (signature.startsWith("v1,")) {
                try {
                    match |= matches(expected, Base64.getDecoder().decode(signature.substring(3)));
                } catch (IllegalArgumentException malformed) {
                    // A list may include entries from a second signing key or scheme.
                }
            }
        }
        if (!match) {
            throw invalid();
        }
        return new Identity(id, "standard:" + id);
    }

    private Identity github(HttpServletRequest request, byte[] key, byte[] body) {
        String signature = requiredHeader(request, "X-Hub-Signature-256");
        String id = requiredHeader(request, "X-GitHub-Delivery");
        if (!signature.matches("sha256=[0-9a-fA-F]{64}") || !id.matches("[A-Za-z0-9_-]{1,200}")
                || !matches(hmac(key, new byte[0], body), HEX.parseHex(signature.substring(7)))) {
            throw invalid();
        }
        try {
            String fingerprint = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            return new Identity(id, "github:" + fingerprint);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private byte[] signingKey(String endpoint, Scheme scheme) throws IOException {
        if (secretDirectory == null) {
            throw new IOException("No signing secret directory");
        }
        Path file = secretDirectory.resolve(endpoint);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Signing key must be a regular file");
        }
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")
                && Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).stream()
                .anyMatch(permission -> permission != PosixFilePermission.OWNER_READ
                        && permission != PosixFilePermission.OWNER_WRITE)) {
            throw new IOException("Signing key permissions must be owner-only");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(1025);
        }
        if (bytes.length > 1024) {
            throw new IOException("Signing key is too large");
        }

        int end = bytes.length;
        while (end > 0 && (bytes[end - 1] == '\n' || bytes[end - 1] == '\r')) {
            end--;
        }
        byte[] key = java.util.Arrays.copyOf(bytes, end);
        if (scheme == Scheme.STANDARD) {
            String encoded = new String(key, StandardCharsets.US_ASCII);
            if (!encoded.startsWith("whsec_")) {
                throw new IllegalArgumentException("Expected whsec_ prefix");
            }
            key = Base64.getDecoder().decode(encoded.substring(6));
        }
        if (key.length < 16) {
            throw new IllegalArgumentException("Key is too short");
        }
        return key;
    }

    private static String requiredHeader(HttpServletRequest request, String name) {
        List<String> values = Collections.list(request.getHeaders(name));
        if (values.size() != 1 || values.getFirst().isEmpty()) {
            throw invalid();
        }
        return values.getFirst();
    }

    private static byte[] hmac(byte[] key, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(prefix);
            return mac.doFinal(body);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean matches(byte[] expected, byte[] provided) {
        return provided.length == DIGEST_BYTES && MessageDigest.isEqual(expected, provided);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired webhook signature");
    }
}
