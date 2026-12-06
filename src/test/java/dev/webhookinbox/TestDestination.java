package dev.webhookinbox;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

public final class TestDestination implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, AtomicInteger> retryCounts = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Request> requests = new ConcurrentLinkedQueue<>();
    private final CountDownLatch releaseTimeouts = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    TestDestination(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.setExecutor(executor);
        server.createContext("/", this::respond);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String url(String path) {
        return "http://127.0.0.1:" + port() + path;
    }

    List<Request> requests(String path) {
        return requests.stream().filter(request -> request.path().equals(path)).toList();
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] payload = exchange.getRequestBody().readNBytes(1_048_577);
            if (payload.length > 1_048_576) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String id = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            requests.add(new Request(path, id, new String(payload, StandardCharsets.UTF_8),
                    exchange.getRequestHeaders().getFirst("Authorization")));
            if ("/large".equals(path)) {
                byte[] response = ("{\"example\":\"" + "a".repeat(16_000) + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().set("Set-Cookie", "session=synthetic-response-token");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                return;
            }
            int status = switch (path) {
                case "/ok", "/redirect-target" -> 204;
                case "/retry" -> retryCounts.computeIfAbsent(id == null ? "" : id, key -> new AtomicInteger())
                        .incrementAndGet() <= 2 ? 500 : 204;
                case "/fail" -> 500;
                case "/timeout" -> {
                    releaseTimeouts.await();
                    yield 204;
                }
                case "/redirect" -> {
                    exchange.getResponseHeaders().set("Location", url("/redirect-target"));
                    yield 307;
                }
                default -> 404;
            };
            exchange.sendResponseHeaders(status, -1);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        releaseTimeouts.countDown();
        server.stop(0);
        executor.shutdownNow();
        released.countDown();
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        try (var destination = new TestDestination(args.length == 0 ? 9090 : Integer.parseInt(args[0]))) {
            System.out.println("Test destination listening at " + destination.url(""));
            destination.released.await();
        }
    }

    record Request(String path, String idempotencyKey, String payload, String authorization) {}
}
