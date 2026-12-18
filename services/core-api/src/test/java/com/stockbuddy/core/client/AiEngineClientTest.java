package com.stockbuddy.core.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AiEngineClientTest {

    private static final String SECRET = "unit-test-internal-secret";

    @Test
    void signsEveryInternalCallAndParsesResponse() throws Exception {
        HmacSigner signer = new HmacSigner();
        AtomicBoolean healthSignatureValid = new AtomicBoolean(false);
        AtomicBoolean batchSignatureValid = new AtomicBoolean(false);
        AtomicReference<String> trace = new AtomicReference<>();
        AtomicReference<String> deadline = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/health", exchange -> {
            String timestamp = exchange.getRequestHeaders().getFirst("X-Timestamp");
            String traceId = exchange.getRequestHeaders().getFirst("X-Trace-Id");
            String signature = exchange.getRequestHeaders().getFirst("X-Signature");
            trace.set(traceId);
            deadline.set(exchange.getRequestHeaders().getFirst("X-Deadline-Ms"));
            healthSignatureValid.set(signature != null
                    && signature.equals(signer.sign(SECRET, "GET", "/internal/v1/health", timestamp, traceId, "")));
            respond(exchange, 200, "{\"status\":\"ok\"}");
        });
        server.createContext("/internal/v1/quotes/batch", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String timestamp = exchange.getRequestHeaders().getFirst("X-Timestamp");
            String traceId = exchange.getRequestHeaders().getFirst("X-Trace-Id");
            String signature = exchange.getRequestHeaders().getFirst("X-Signature");
            batchSignatureValid.set(signature != null
                    && signature.equals(signer.sign(SECRET, "POST", "/internal/v1/quotes/batch", timestamp, traceId, body)));
            respond(exchange, 200, "{\"items\":[]}");
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            AiEngineClient client = new AiEngineClient(new ObjectMapper(), signer,
                    "http://127.0.0.1:" + port, SECRET, 5000);

            Map<String, Object> health = client.health();
            assertThat(health).containsEntry("status", "ok");

            Map<String, Object> quotes = client.batchQuotes(Map.of(
                    "items", List.of(Map.of("market", "A_SHARE", "secid", "1.600519"))));
            assertThat(quotes).containsKey("items");

            assertThat(healthSignatureValid.get()).isTrue();
            assertThat(batchSignatureValid.get()).isTrue();
            assertThat(trace.get()).isNotBlank();
            assertThat(deadline.get()).isEqualTo("5000");
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
