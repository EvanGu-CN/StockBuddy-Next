package com.stockbuddy.core.research.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.HmacSigner;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.TraceMdcFilter;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Signed streaming client for the single interactive AI channel
 * ({@code POST /internal/v1/research/ask/stream}).
 *
 * <p>Unlike every other AI capability this one does not go through Kafka: token-level SSE
 * frames are read line by line and handed to the caller's sink, which forwards them to the
 * browser. HMAC headers are identical to the JSON endpoints, so the Python side can reuse
 * {@code require_internal_auth}.
 */
@Component
public class AskDypStreamClient {

    public static final String PATH = "/internal/v1/research/ask/stream";

    /** Receives one SSE frame: the event name plus its raw JSON data payload. */
    @FunctionalInterface
    public interface EventSink {
        void onEvent(String event, String data);
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final HmacSigner hmacSigner;
    private final String baseUrl;
    private final String hmacSecret;

    public AskDypStreamClient(ObjectMapper objectMapper, HmacSigner hmacSigner,
                              @Value("${stockbuddy.ai-engine.base-url:http://127.0.0.1:8091}") String baseUrl,
                              @Value("${stockbuddy.internal.hmac-secret}") String hmacSecret) {
        this.objectMapper = objectMapper;
        this.hmacSigner = hmacSigner;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.hmacSecret = hmacSecret;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * Blocking streaming call. Must be invoked on a virtual thread: it returns only after the
     * upstream stream is closed.
     */
    public void stream(Object body, long deadlineMs, EventSink sink) {
        String json = toJson(body);
        String traceId = currentTraceId();
        String timestamp = String.valueOf(System.currentTimeMillis());
        Map<String, String> headers = hmacSigner.buildHeaders(hmacSecret, "POST", PATH, timestamp,
                traceId, json, deadlineMs);

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + PATH))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMillis(Math.max(1_000, deadlineMs)))
                .POST(HttpRequest.BodyPublishers.ofString(json));
        headers.forEach(builder::header);

        HttpResponse<Stream<String>> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofLines());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "问段永平流式调用被中断");
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "问段永平流式调用失败: " + ex.getMessage());
        }
        if (response.statusCode() >= 400) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR,
                    "问段永平流式上游返回 " + response.statusCode());
        }

        String currentEvent = "message";
        try (Stream<String> lines = response.body()) {
            Iterator<String> iterator = lines.iterator();
            while (iterator.hasNext()) {
                String line = iterator.next();
                if (line.isEmpty()) {
                    currentEvent = "message";
                } else if (line.startsWith("event:")) {
                    currentEvent = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    sink.onEvent(currentEvent, line.substring("data:".length()).trim());
                }
            }
        }
    }

    private String toJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body == null ? Map.of() : body);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "流式请求序列化失败");
        }
    }

    private String currentTraceId() {
        String traceId = MDC.get(TraceMdcFilter.TRACE_ID);
        return traceId == null ? UUID.randomUUID().toString().replace("-", "") : traceId;
    }
}
