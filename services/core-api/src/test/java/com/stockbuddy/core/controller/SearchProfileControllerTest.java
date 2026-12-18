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
class SearchProfileControllerTest {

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
    void searchProfileEndpointsRequireAuthentication() throws Exception {
        mockMvc.perform(get("/api/v2/settings/search-profiles"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void searchKeyIsSealedWithDefaultEndpointsAndNeverLeaked() throws Exception {
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of(
                "ciphertext", "gAAAAA-search-cipher",
                "key_hint", "tvl***8f2a"));
        String token = registerAndLogin();

        MvcResult saved = mockMvc.perform(post("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "tavily-main",
                                "providerType", "tavily",
                                "apiKey", "tvly-plaintext-secret-8f2a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.providerType").value("TAVILY"))
                .andExpect(jsonPath("$.data.apiBase").value("https://api.tavily.com/search"))
                .andExpect(jsonPath("$.data.searchTopic").value("finance"))
                .andExpect(jsonPath("$.data.keyHint").value("tvl***8f2a"))
                .andExpect(jsonPath("$.data.active").value(true))
                .andReturn();

        String body = saved.getResponse().getContentAsString();
        assertThat(body).doesNotContain("tvly-plaintext-secret-8f2a");
        assertThat(body).doesNotContain("gAAAAA-search-cipher");
    }

    @Test
    void rejectsUnsupportedProviderTypeAndInvalidApiBase() throws Exception {
        String token = registerAndLogin();

        mockMvc.perform(post("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "unknown-search",
                                "providerType", "BING_CUSTOM",
                                "apiKey", "key-123456"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "bad-url",
                                "providerType", "SERPER",
                                "apiBase", "ftp://google.serper.dev/search",
                                "apiKey", "key-123456"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void activateDeactivateUpdateAndDeleteLifecycleWithUserIsolation() throws Exception {
        when(aiEngineClient.sealKey(any()))
                .thenReturn(Map.of("ciphertext", "gAAAAA-c1", "key_hint", "tvl***1111"))
                .thenReturn(Map.of("ciphertext", "gAAAAA-c2", "key_hint", "bch***2222"))
                .thenReturn(Map.of("ciphertext", "gAAAAA-c3", "key_hint", "srp***3333"));
        String ownerToken = registerAndLogin();
        String otherToken = registerAndLogin();

        MvcResult first = mockMvc.perform(post("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "tavily-prod",
                                "providerType", "TAVILY",
                                "searchTopic", "general",
                                "apiKey", "tvly-key-1111"))))
                .andExpect(status().isOk())
                .andReturn();
        long firstId = objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        MvcResult second = mockMvc.perform(post("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "bocha-main",
                                "providerType", "BOCHA",
                                "apiKey", "bocha-key-2222"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.apiBase").value("https://api.bochaai.com/v1/web-search"))
                .andExpect(jsonPath("$.data.active").value(true))
                .andReturn();
        long secondId = objectMapper.readTree(second.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Only second profile is active
        mockMvc.perform(get("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[?(@.id==" + firstId + ")].active").value(false))
                .andExpect(jsonPath("$.data[?(@.id==" + secondId + ")].active").value(true));

        // Activate first
        mockMvc.perform(post("/api/v2/settings/search-profiles/" + firstId + "/activate")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));

        // Deactivate first -> none active
        mockMvc.perform(post("/api/v2/settings/search-profiles/" + firstId + "/deactivate")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));

        // Update metadata without apiKey -> sealKey count stays 2
        mockMvc.perform(put("/api/v2/settings/search-profiles/" + secondId)
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "bocha-renamed",
                                "providerType", "BOCHA",
                                "apiBase", "https://api.bochaai.com/v1/web-search"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.providerName").value("bocha-renamed"))
                .andExpect(jsonPath("$.data.keyHint").value("bch***2222"));
        verify(aiEngineClient, times(2)).sealKey(any());

        // Duplicate name -> 409
        mockMvc.perform(put("/api/v2/settings/search-profiles/" + secondId)
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "tavily-prod",
                                "providerType", "BOCHA"))))
                .andExpect(status().isConflict());

        // Rotate key via PUT -> sealKey count becomes 3
        mockMvc.perform(put("/api/v2/settings/search-profiles/" + secondId)
                        .header("Authorization", "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "serper-switched",
                                "providerType", "SERPER",
                                "apiKey", "serper-key-3333"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.providerType").value("SERPER"))
                .andExpect(jsonPath("$.data.apiBase").value("https://google.serper.dev/search"))
                .andExpect(jsonPath("$.data.keyHint").value("srp***3333"));
        verify(aiEngineClient, times(3)).sealKey(any());

        // Cross-user isolation -> 404
        mockMvc.perform(put("/api/v2/settings/search-profiles/" + firstId)
                        .header("Authorization", "Bearer " + otherToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "providerName", "hijack",
                                "providerType", "TAVILY"))))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v2/settings/search-profiles/" + firstId + "/activate")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v2/settings/search-profiles/" + firstId + "/deactivate")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/settings/search-profiles/" + firstId)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());

        // Owner deletes first
        mockMvc.perform(delete("/api/v2/settings/search-profiles/" + firstId)
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/settings/search-profiles")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(secondId));
    }

    private String registerAndLogin() throws Exception {
        String username = "srch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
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
