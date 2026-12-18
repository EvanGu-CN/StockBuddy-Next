package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiProfileControllerTest {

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
    void byokKeyIsSealedAndOnlyHintIsReturned() throws Exception {
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of(
                "ciphertext", "gAAAAA-sealed-secret",
                "key_hint", "sk-***8f2a"));
        String token = registerAndLogin();

        MvcResult saved = mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek",
                                "apiBase", "https://api.deepseek.com/v1",
                                "modelName", "deepseek-chat",
                                "apiKey", "sk-plaintext-secret-8f2a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.keyHint").value("sk-***8f2a"))
                .andReturn();

        String body = saved.getResponse().getContentAsString();
        assertThat(body).doesNotContain("sk-plaintext-secret-8f2a");
        assertThat(body).doesNotContain("gAAAAA-sealed-secret");

        mockMvc.perform(get("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].keyHint").value("sk-***8f2a"))
                .andExpect(jsonPath("$.data[0].modelName").value("deepseek-chat"));
    }

    @Test
    void aiProfileEndpointsRequireAuthentication() throws Exception {
        mockMvc.perform(get("/api/v2/settings/ai-profiles"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void savingASecondProfileMakesItTheOnlyActiveOne() throws Exception {
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of(
                "ciphertext", "gAAAAA-sealed-secret",
                "key_hint", "sk-***8f2a"));
        String token = registerAndLogin();

        mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek",
                                "apiBase", "https://api.deepseek.com/v1",
                                "modelName", "deepseek-chat",
                                "apiKey", "sk-first-8f2a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));

        mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "volcano",
                                "apiBase", "https://ark.cn-beijing.volces.com/api/plan/v3",
                                "modelName", "deepseek-v4.1-flash",
                                "apiKey", "sk-second-8f2a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));

        // 刚保存的配置是唯一生效项，旧配置自动停用 —— 这就是「我配置的启动了」
        mockMvc.perform(get("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[?(@.providerName=='volcano')].active").value(true))
                .andExpect(jsonPath("$.data[?(@.providerName=='deepseek')].active").value(false));

        // 手动切换回第一份配置
        mockMvc.perform(post("/api/v2/settings/ai-profiles/activate")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("providerName", "deepseek"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));

        mockMvc.perform(get("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.providerName=='deepseek')].active").value(true))
                .andExpect(jsonPath("$.data[?(@.providerName=='volcano')].active").value(false));
    }

    @Test
    void activateRejectsUnknownProviderWith404() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(post("/api/v2/settings/ai-profiles/activate")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("providerName", "not-saved"))))
                .andExpect(status().isNotFound());
    }

    @Test
    void unknownRouteIs404Not500() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(post("/api/v2/settings/ai-profiles/activate-unknown")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void wrongHttpMethodIs405Not500() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(get("/api/v2/settings/ai-profiles/activate")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void updateMetadataWithoutApiKeyKeepsExistingKeyAndSupportsRotation() throws Exception {
        when(aiEngineClient.sealKey(any()))
                .thenReturn(Map.of("ciphertext", "gAAAAA-first-cipher", "key_hint", "sk-***1111"))
                .thenReturn(Map.of("ciphertext", "gAAAAA-rotated-cipher", "key_hint", "sk-***9999"));
        String token = registerAndLogin();

        MvcResult created = mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek",
                                "apiBase", "https://api.deepseek.com/v1",
                                "modelName", "deepseek-chat",
                                "apiKey", "sk-initial-key-1111"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.keyHint").value("sk-***1111"))
                .andReturn();

        long id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Update metadata without passing apiKey -> sealKey is NOT called again, keyHint preserved
        mockMvc.perform(put("/api/v2/settings/ai-profiles/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek-v2",
                                "apiBase", "https://api.deepseek.com/v1",
                                "modelName", "deepseek-reasoner",
                                "thinkingEnabled", false,
                                "webSearchEnabled", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.providerName").value("deepseek-v2"))
                .andExpect(jsonPath("$.data.modelName").value("deepseek-reasoner"))
                .andExpect(jsonPath("$.data.keyHint").value("sk-***1111"))
                .andExpect(jsonPath("$.data.thinkingEnabled").value(false))
                .andExpect(jsonPath("$.data.webSearchEnabled").value(false))
                .andExpect(jsonPath("$.data.active").value(true));

        verify(aiEngineClient, times(1)).sealKey(any());

        // Rotate apiKey via PUT
        MvcResult rotated = mockMvc.perform(put("/api/v2/settings/ai-profiles/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek-v2",
                                "apiBase", "https://api.deepseek.com/v1",
                                "modelName", "deepseek-reasoner",
                                "apiKey", "sk-rotated-key-9999"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.keyHint").value("sk-***9999"))
                .andReturn();

        String rotatedBody = rotated.getResponse().getContentAsString();
        assertThat(rotatedBody).doesNotContain("sk-rotated-key-9999");
        assertThat(rotatedBody).doesNotContain("gAAAAA-rotated-cipher");
        verify(aiEngineClient, times(2)).sealKey(any());
    }

    @Test
    void updateRejectsDuplicateProviderNameWith409() throws Exception {
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of(
                "ciphertext", "gAAAAA-sealed-secret",
                "key_hint", "sk-***8f2a"));
        String token = registerAndLogin();

        mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek",
                                "modelName", "deepseek-chat",
                                "apiKey", "sk-first-8f2a"))))
                .andExpect(status().isOk());

        MvcResult second = mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "volcano",
                                "modelName", "deepseek-v4",
                                "apiKey", "sk-second-8f2a"))))
                .andExpect(status().isOk())
                .andReturn();

        long secondId = objectMapper.readTree(second.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mockMvc.perform(put("/api/v2/settings/ai-profiles/" + secondId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek",
                                "modelName", "deepseek-v4"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void deleteRemovesProfileWithoutAutoActivatingOtherProfilesAndIsolatesUsers() throws Exception {
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of(
                "ciphertext", "gAAAAA-sealed-secret",
                "key_hint", "sk-***8f2a"));
        String ownerToken = registerAndLogin();
        String otherToken = registerAndLogin();

        mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "deepseek",
                                "modelName", "deepseek-chat",
                                "apiKey", "sk-first-8f2a"))))
                .andExpect(status().isOk());

        MvcResult second = mockMvc.perform(post("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "volcano",
                                "modelName", "deepseek-v4",
                                "apiKey", "sk-second-8f2a"))))
                .andExpect(status().isOk())
                .andReturn();

        long activeId = objectMapper.readTree(second.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Unauthenticated PUT/DELETE -> 401
        mockMvc.perform(put("/api/v2/settings/ai-profiles/" + activeId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "volcano",
                                "modelName", "deepseek-v4"))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/api/v2/settings/ai-profiles/" + activeId))
                .andExpect(status().isUnauthorized());

        // Cross-user PUT/DELETE -> 404
        mockMvc.perform(put("/api/v2/settings/ai-profiles/" + activeId)
                        .header("Authorization", "Bearer " + otherToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "hijacked",
                                "modelName", "hijacked"))))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/settings/ai-profiles/" + activeId)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());

        // Owner deletes active profile -> remaining profile stays inactive
        mockMvc.perform(delete("/api/v2/settings/ai-profiles/" + activeId)
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/settings/ai-profiles")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].providerName").value("deepseek"))
                .andExpect(jsonPath("$.data[0].active").value(false));
    }

    private String registerAndLogin() throws Exception {
        String username = "ai_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        return node.path("data").path("token").asText();
    }
}
