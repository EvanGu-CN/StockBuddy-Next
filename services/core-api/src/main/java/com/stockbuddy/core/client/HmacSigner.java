package com.stockbuddy.core.client;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * HMAC-SHA256 signing for internal Java -> ai-engine calls.
 *
 * <p>Canonical string: {@code METHOD \n PATH \n TIMESTAMP \n TRACE_ID \n BODY}
 * (BODY is the exact JSON payload; empty string for GET).</p>
 */
@Component
public class HmacSigner {

    public String sign(String secret, String method, String path, String timestamp, String traceId, String body) {
        String canonical = method + "\n" + path + "\n" + timestamp + "\n" + traceId + "\n"
                + (body == null ? "" : body);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to compute HMAC signature", ex);
        }
    }

    public Map<String, String> buildHeaders(String secret, String method, String path,
                                            String timestamp, String traceId, String body, long deadlineMs) {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Timestamp", timestamp);
        headers.put("X-Trace-Id", traceId);
        headers.put("X-Signature", sign(secret, method, path, timestamp, traceId, body));
        headers.put("X-Deadline-Ms", String.valueOf(deadlineMs));
        return headers;
    }
}
