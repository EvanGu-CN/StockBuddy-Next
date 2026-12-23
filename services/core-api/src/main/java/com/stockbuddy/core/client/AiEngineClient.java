package com.stockbuddy.core.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.TraceMdcFilter;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * HMAC-signed internal HTTP client to the Python ai-engine.
 */
@Component
public class AiEngineClient {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {
            };

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final HmacSigner hmacSigner;
    private final String hmacSecret;
    private final long deadlineMs;

    public AiEngineClient(ObjectMapper objectMapper,
                          HmacSigner hmacSigner,
                          @Value("${stockbuddy.ai-engine.base-url:http://127.0.0.1:8091}") String baseUrl,
                          @Value("${stockbuddy.internal.hmac-secret}") String hmacSecret,
                          @Value("${stockbuddy.internal.deadline-ms:60000}") long deadlineMs) {
        this.objectMapper = objectMapper;
        this.hmacSigner = hmacSigner;
        this.hmacSecret = hmacSecret;
        this.deadlineMs = deadlineMs;
        this.restClient = RestClient.builder().baseUrl(baseUrl).build();
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> health() {
        return get("/internal/v1/health");
    }

    @TimeLimiter(name = "aiEngine")
    public CompletableFuture<Map<String, Object>> healthAsync() {
        return CompletableFuture.supplyAsync(this::health);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> batchQuotes(Object body) {
        return post("/internal/v1/quotes/batch", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> kline(Object body) {
        return post("/internal/v1/quotes/kline", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> resolveStocks(Object body) {
        return post("/internal/v1/stocks/resolve", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> fundamentals(Object body) {
        return post("/internal/v1/company/fundamentals", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> valuationHistory(Object body) {
        return post("/internal/v1/company/valuation-history", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> fxRate(Object body) {
        return post("/internal/v1/market/fx", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> marketIndices(Object body) {
        return post("/internal/v1/market/indices", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> indexValuationHistory(Object body) {
        return post("/internal/v1/market/index-valuation", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> marketBreadth(Object body) {
        return post("/internal/v1/market/breadth", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> marketSectors(Object body) {
        return post("/internal/v1/market/sectors", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> watchlistNews(Object body) {
        return post("/internal/v1/research/watchlist-news", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> sealKey(Object body) {
        return post("/internal/v1/crypto/seal-key", body);
    }

    /** Probe a user's encrypted LLM profile in ai-engine without retrying or returning the raw key. */
    public Map<String, Object> testLlmProfile(Object body) {
        return post("/internal/v1/profiles/test-llm", body);
    }

    /** Probe a user's encrypted Search profile in ai-engine without retrying or returning the raw key. */
    public Map<String, Object> testSearchProfile(Object body) {
        return post("/internal/v1/profiles/test-search", body);
    }

    /**
     * Ingest a PDF into RAG. Deliberately skips retry and the shared {@code aiEngine}
     * circuit breaker so ~27MB base64 payloads are not auto-retried and bad PDFs do not trip
     * quote/market endpoints.
     */
    public Map<String, Object> ragIngest(Object body) {
        return post("/internal/v1/rag/ingest", body);
    }

    /**
     * Trigger official periodic report sync (CNINFO / HKEX) into the shared RAG store.
     * Deliberately skips retry and the shared circuit breaker so slow PDF parses do not
     * auto-retry or trip market/quote endpoints.
     */
    public Map<String, Object> ragSyncFilings(Object body) {
        return post("/internal/v1/rag/sync-filings", body);
    }

    @CircuitBreaker(name = "aiEngine")
    @Retry(name = "aiEngine")
    public Map<String, Object> ragSearch(Object body) {
        return post("/internal/v1/rag/search", body);
    }

    /**
     * O-03: run the fixed 30-case offline eval once.
     *
     * <p>Deliberately not retried: each successful call persists a new eval run, so an
     * automatic retry after a timeout would create duplicate baselines.
     */
    public Map<String, Object> runEval() {
        return runEval("DRY_RUN", null);
    }

    public Map<String, Object> runEval(String mode, Integer limit) {
        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("persist", true);
        payload.put("mode", mode == null || mode.isBlank() ? "DRY_RUN" : mode);
        if (limit != null) {
            payload.put("limit", limit);
        }
        return post("/internal/v1/eval/run", payload);
    }

    /** O-06：固定样本的 Prompt injection 隔离演练（不读用户数据、不调用模型）。 */
    public Map<String, Object> securityPromptInjectionDrill() {
        return post("/internal/v1/security/prompt-injection", Map.of());
    }

    /**
     * O-06：HMAC 演练探针，返回 HTTP 状态码而不是抛异常。
     *
     * <p>``timestampOffsetMs`` 用于构造回拨时间戳；``tamperSignature`` 会篡改签名末位，
     * 两者都应得到 401，用于证明防重放与防篡改真实生效。
     */
    public int securityHmacProbe(long timestampOffsetMs, boolean tamperSignature) {
        String path = "/internal/v1/security/hmac-echo";
        String body = "{}";
        String traceId = currentTraceId();
        String timestamp = String.valueOf(System.currentTimeMillis() + timestampOffsetMs);
        Map<String, String> headers = hmacSigner.buildHeaders(
                hmacSecret, "POST", path, timestamp, traceId, body, deadlineMs);
        if (tamperSignature) {
            String signature = headers.get("X-Signature");
            char last = signature.charAt(signature.length() - 1);
            headers.put("X-Signature",
                    signature.substring(0, signature.length() - 1) + (last == '0' ? '1' : '0'));
        }
        try {
            restClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(httpHeaders -> headers.forEach(httpHeaders::add))
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            return 200;
        } catch (RestClientResponseException ex) {
            return ex.getStatusCode().value();
        }
    }

    private Map<String, Object> get(String path) {
        String traceId = currentTraceId();
        String timestamp = String.valueOf(System.currentTimeMillis());
        Map<String, String> headers = hmacSigner.buildHeaders(hmacSecret, "GET", path, timestamp, traceId, "", deadlineMs);
        return restClient.get()
                .uri(path)
                .headers(httpHeaders -> headers.forEach(httpHeaders::add))
                .retrieve()
                .body(MAP_TYPE);
    }

    private Map<String, Object> post(String path, Object body) {
        String json = toJson(body);
        String traceId = currentTraceId();
        String timestamp = String.valueOf(System.currentTimeMillis());
        Map<String, String> headers = hmacSigner.buildHeaders(hmacSecret, "POST", path, timestamp, traceId, json, deadlineMs);
        return restClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(httpHeaders -> headers.forEach(httpHeaders::add))
                .body(json)
                .retrieve()
                .body(MAP_TYPE);
    }

    private String toJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body == null ? Map.of() : body);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "上游请求序列化失败");
        }
    }

    private String currentTraceId() {
        String traceId = MDC.get(TraceMdcFilter.TRACE_ID);
        return traceId == null ? UUID.randomUUID().toString().replace("-", "") : traceId;
    }
}
