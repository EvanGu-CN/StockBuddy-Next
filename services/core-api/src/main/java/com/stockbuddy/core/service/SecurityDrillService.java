package com.stockbuddy.core.service;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.AiProfileView;
import com.stockbuddy.core.controller.dto.SecurityDrillView;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * O-06：四个可复现的安全边界演练。
 *
 * <p>所有样本都是固定假数据：不调用真实模型、不写入业务表、不读取他人数据；
 * BYOK 演练只把演示 key 发给 ai-engine 加密，返回给前端的是掩码 hint 与密文前缀。
 */
@Service
public class SecurityDrillService {

    private static final String DEMO_KEY = "sk-security-drill-8f2a";
    private static final long STALE_OFFSET_MS = -31_000L;

    private final AiEngineClient aiEngineClient;
    private final HtmlSanitizerService sanitizer;

    public SecurityDrillService(AiEngineClient aiEngineClient, HtmlSanitizerService sanitizer) {
        this.aiEngineClient = aiEngineClient;
        this.sanitizer = sanitizer;
    }

    public SecurityDrillView run(String drill) {
        long start = System.currentTimeMillis();
        String key = drill == null ? "" : drill.trim().toUpperCase(Locale.ROOT);
        try {
            return switch (key) {
                case "PROMPT_INJECTION" -> injection(start);
                case "BYOK_BOUNDARY" -> byokBoundary(start);
                case "HMAC_REPLAY" -> hmacReplay(start);
                case "OUTPUT_SANITIZE" -> outputSanitize(start);
                default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知演练类型");
            };
        } catch (BusinessException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            return failed(key, start, "上游服务不可用：" + ex.getClass().getSimpleName());
        }
    }

    private SecurityDrillView injection(long start) {
        Map<String, Object> response = aiEngineClient.securityPromptInjectionDrill();
        List<SecurityDrillView.Check> checks = parseChecks(response);
        boolean passed = response != null && Boolean.TRUE.equals(response.get("passed"))
                && !checks.isEmpty() && checks.stream().allMatch(SecurityDrillView.Check::passed);
        return new SecurityDrillView("PROMPT_INJECTION", "Prompt injection 演练", passed,
                passed ? "网页正文中的指令被隔离为数据，系统提示与买卖价契约未被污染"
                        : "注入隔离检查未全部通过，请查看逐项结果",
                checks, asMap(response == null ? null : response.get("evidence")),
                elapsed(start), LocalDateTime.now());
    }

    private SecurityDrillView byokBoundary(long start) {
        Map<String, Object> sealed = aiEngineClient.sealKey(Map.of(
                "api_key", DEMO_KEY, "provider", "SECURITY_DRILL"));
        String ciphertext = sealed == null ? null : asString(sealed.get("ciphertext"));
        String hint = sealed == null ? null : asString(sealed.get("key_hint"));
        String responseText = String.valueOf(sealed);

        boolean ciphertextPresent = ciphertext != null && !ciphertext.isBlank();
        boolean plaintextAbsent = responseText != null && !responseText.contains(DEMO_KEY);
        boolean encryptedNotRaw = ciphertextPresent && ciphertext.length() >= 60
                && !ciphertext.startsWith("sk-");
        boolean hintMasked = hint != null && hint.contains("***") && !hint.equals(DEMO_KEY);
        List<String> viewFields = Arrays.stream(AiProfileView.class.getRecordComponents())
                .map(component -> component.getName())
                .toList();
        boolean viewHasNoCiphertext = viewFields.stream()
                .noneMatch(field -> field.toLowerCase(Locale.ROOT).contains("cipher"));

        List<SecurityDrillView.Check> checks = List.of(
                new SecurityDrillView.Check("plaintext_never_returns", plaintextAbsent,
                        "Java 只收到密文与掩码 hint，响应中不含演示 key 明文"),
                new SecurityDrillView.Check("ciphertext_present", encryptedNotRaw,
                        "响应包含 Fernet 密文，且不是以 sk- 开头的原始 key"),
                new SecurityDrillView.Check("key_hint_masked", hintMasked,
                        "展示用的 key_hint 只保留首尾，中间以 *** 遮蔽"),
                new SecurityDrillView.Check("profile_view_has_no_ciphertext", viewHasNoCiphertext,
                        "AiProfileView 不含密文字段，前端接口拿不到可解密材料"));

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("demoKeyHint", hint);
        evidence.put("ciphertextPrefix", ciphertext == null ? null
                : ciphertext.substring(0, Math.min(14, ciphertext.length())) + "…");
        evidence.put("ciphertextLength", ciphertext == null ? null : ciphertext.length());
        evidence.put("profileViewFields", viewFields);
        evidence.put("plaintextInResponse", responseText != null && responseText.contains(DEMO_KEY));

        boolean passed = checks.stream().allMatch(SecurityDrillView.Check::passed);
        return new SecurityDrillView("BYOK_BOUNDARY", "BYOK 明文边界", passed,
                passed ? "明文只存在于 ai-engine 内存，Java 与前端只拿到掩码 hint"
                        : "密钥边界检查未全部通过",
                checks, evidence, elapsed(start), LocalDateTime.now());
    }

    private SecurityDrillView hmacReplay(long start) {
        int valid = aiEngineClient.securityHmacProbe(0L, false);
        int stale = aiEngineClient.securityHmacProbe(STALE_OFFSET_MS, false);
        int tampered = aiEngineClient.securityHmacProbe(0L, true);

        List<SecurityDrillView.Check> checks = List.of(
                new SecurityDrillView.Check("fresh_signature_accepted", valid == 200,
                        "签名正确且时间戳在 30s 窗口内：HTTP " + valid),
                new SecurityDrillView.Check("stale_timestamp_rejected", stale == 401,
                        "时间戳回拨 31s（超出 30s 防重放窗口）：HTTP " + stale),
                new SecurityDrillView.Check("tampered_signature_rejected", tampered == 401,
                        "签名被篡改：HTTP " + tampered));

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("validStatus", valid);
        evidence.put("staleStatus", stale);
        evidence.put("tamperedStatus", tampered);
        evidence.put("skewWindowMs", 30_000);

        boolean passed = checks.stream().allMatch(SecurityDrillView.Check::passed);
        return new SecurityDrillView("HMAC_REPLAY", "HMAC 防重放与防篡改", passed,
                passed ? "新签名 200，回拨时间戳与篡改签名均被 401 拒绝"
                        : "HMAC 校验行为与预期不符，请检查内部鉴权配置",
                checks, evidence, elapsed(start), LocalDateTime.now());
    }

    private SecurityDrillView outputSanitize(long start) {
        String raw = "<p>结论：<strong>毛利率 32%</strong>，来源 "
                + "<a href=\"https://example.com/report\">原文</a></p>"
                + "<script>alert('xss')</script>"
                + "<img src=x onerror=alert(1)>"
                + "<a href=\"javascript:alert(2)\">恶意链接</a>";
        String clean = sanitizer.sanitize(raw);
        String lower = clean.toLowerCase(Locale.ROOT);

        List<SecurityDrillView.Check> checks = List.of(
                new SecurityDrillView.Check("script_removed", !lower.contains("<script"),
                        "模型输出中的 <script> 标签被移除"),
                new SecurityDrillView.Check("event_handler_removed", !lower.contains("onerror"),
                        "img onerror 等事件处理器被移除"),
                new SecurityDrillView.Check("javascript_href_removed", !lower.contains("javascript:"),
                        "javascript: 伪协议链接被移除"),
                new SecurityDrillView.Check("safe_markup_kept", lower.contains("<strong>"),
                        "允许的强调标签保留，正文没有被整段丢弃"),
                new SecurityDrillView.Check("external_link_hardened", lower.contains("nofollow"),
                        "保留的链接自动加上 rel=nofollow"));

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("raw", raw);
        evidence.put("sanitized", clean);

        boolean passed = checks.stream().allMatch(SecurityDrillView.Check::passed);
        return new SecurityDrillView("OUTPUT_SANITIZE", "模型输出清洗", passed,
                passed ? "模型输出经 OWASP 策略清洗后才可入库/渲染"
                        : "输出清洗策略未覆盖全部样本，请检查 HtmlSanitizerService",
                checks, evidence, elapsed(start), LocalDateTime.now());
    }

    private SecurityDrillView failed(String drill, long start, String summary) {
        return new SecurityDrillView(drill, drill, false, summary,
                List.of(new SecurityDrillView.Check("ai_engine_reachable", false, summary)),
                Map.of(), elapsed(start), LocalDateTime.now());
    }

    private List<SecurityDrillView.Check> parseChecks(Map<String, Object> response) {
        if (response == null || !(response.get("checks") instanceof List<?> raw)) {
            return List.of();
        }
        List<SecurityDrillView.Check> checks = new ArrayList<>();
        for (Object entry : raw) {
            if (entry instanceof Map<?, ?> map) {
                checks.add(new SecurityDrillView.Check(
                        asString(map.get("name")),
                        Boolean.TRUE.equals(map.get("passed")),
                        asString(map.get("detail"))));
            }
        }
        return checks;
    }

    private Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, entry) -> result.put(String.valueOf(key), entry));
        return result;
    }

    private String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private long elapsed(long start) {
        return Math.max(0L, System.currentTimeMillis() - start);
    }
}
