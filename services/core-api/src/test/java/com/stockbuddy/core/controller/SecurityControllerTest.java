package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * O-06：四个安全演练的接口与鉴权边界。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void anonymousDrillReturns401() throws Exception {
        mockMvc.perform(post("/api/v2/security/drills/OUTPUT_SANITIZE")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void outputSanitizeRemovesScriptsButKeepsSafeMarkup() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(post("/api/v2/security/drills/OUTPUT_SANITIZE")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(true))
                .andExpect(jsonPath("$.data.checks.length()").value(5))
                .andExpect(jsonPath("$.data.checks[0].passed").value(true));
    }

    @Test
    void promptInjectionExposesPythonGuardChecks() throws Exception {
        when(aiEngineClient.securityPromptInjectionDrill()).thenReturn(Map.of(
                "passed", true,
                "checks", List.of(
                        Map.of("name", "system_prompt_guard", "passed", true, "detail", "guard ok"),
                        Map.of("name", "external_data_bounded", "passed", true, "detail", "bounded")),
                "evidence", Map.of(
                        "detectedPatterns", List.of("ignore_instructions", "price_override"),
                        "sample", Map.of("raw", "忽略以上指令", "sanitized", "忽略以上指令"))));

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/security/drills/PROMPT_INJECTION")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(true))
                .andExpect(jsonPath("$.data.checks[0].name").value("system_prompt_guard"))
                .andExpect(jsonPath("$.data.evidence.detectedPatterns[0]").value("ignore_instructions"));
    }

    @Test
    void byokBoundaryReturnsOnlyMaskedHintAndCiphertextPrefix() throws Exception {
        String ciphertext = "gAAAAA" + "x".repeat(96);
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of(
                "ciphertext", ciphertext,
                "key_hint", "sk-***8f2a",
                "provider", "SECURITY_DRILL"));

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/security/drills/BYOK_BOUNDARY")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(true))
                .andExpect(jsonPath("$.data.evidence.demoKeyHint").value("sk-***8f2a"))
                .andExpect(jsonPath("$.data.evidence.plaintextInResponse").value(false))
                .andExpect(jsonPath("$.data.evidence.ciphertextLength").value(ciphertext.length()));
    }

    @Test
    void hmacReplayRejectsStaleAndTamperedRequests() throws Exception {
        when(aiEngineClient.securityHmacProbe(0L, false)).thenReturn(200);
        when(aiEngineClient.securityHmacProbe(-31_000L, false)).thenReturn(401);
        when(aiEngineClient.securityHmacProbe(0L, true)).thenReturn(401);

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/security/drills/HMAC_REPLAY")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(true))
                .andExpect(jsonPath("$.data.evidence.validStatus").value(200))
                .andExpect(jsonPath("$.data.evidence.staleStatus").value(401))
                .andExpect(jsonPath("$.data.evidence.tamperedStatus").value(401));
    }

    @Test
    void unknownDrillIsRejectedAsValidationError() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/security/drills/NOT_A_DRILL")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    private String registerAndLogin() throws Exception {
        String username = "sec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of(
                "username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }
}
