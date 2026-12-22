package com.stockbuddy.core.service;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.AiProfileRequest;
import com.stockbuddy.core.controller.dto.AiProfileView;
import com.stockbuddy.core.controller.dto.ConnectivityTestView;
import com.stockbuddy.core.controller.dto.SearchProfileRequest;
import com.stockbuddy.core.controller.dto.SearchProfileView;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class ProfileConnectivityTest {

    private static final AtomicLong USER_SEQ = new AtomicLong(92000L);

    @Autowired
    private AiProfileService aiProfileService;

    @Autowired
    private SearchProfileService searchProfileService;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void llmProfileTestForwardsCiphertextAndRejectsCrossUser() {
        long owner = USER_SEQ.incrementAndGet();
        long other = USER_SEQ.incrementAndGet();
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of("ciphertext", "cipher-llm-1", "key_hint", "sk-***1234"));
        when(aiEngineClient.testLlmProfile(any())).thenReturn(Map.of(
                "ok", true, "latencyMs", 240, "model", "deepseek-chat", "message", "连接成功"));

        AiProfileView saved = aiProfileService.save(owner, new AiProfileRequest(
                "deepseek", "https://api.deepseek.com/v1", "deepseek-chat", "sk-test-1234", true, true));

        ConnectivityTestView result = aiProfileService.test(owner, saved.id());
        assertThat(result.ok()).isTrue();
        assertThat(result.latencyMs()).isEqualTo(240L);
        assertThat(result.model()).isEqualTo("deepseek-chat");

        BusinessException err = catchThrowableOfType(
                () -> aiProfileService.test(other, saved.id()), BusinessException.class);
        assertThat(err.errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void searchProfileTestForwardsCiphertextAndRejectsCrossUser() {
        long owner = USER_SEQ.incrementAndGet();
        long other = USER_SEQ.incrementAndGet();
        when(aiEngineClient.sealKey(any())).thenReturn(Map.of("ciphertext", "cipher-srch-1", "key_hint", "tvl***5678"));
        when(aiEngineClient.testSearchProfile(any())).thenReturn(Map.of(
                "ok", true, "latencyMs", 310, "hits", 2, "message", "连接成功，返回 2 条结果"));

        SearchProfileView saved = searchProfileService.save(owner, new SearchProfileRequest(
                "tavily-test", "TAVILY", "https://api.tavily.com/search", "finance", "tvly-test-5678"));

        ConnectivityTestView result = searchProfileService.test(owner, saved.id());
        assertThat(result.ok()).isTrue();
        assertThat(result.hits()).isEqualTo(2);

        BusinessException err = catchThrowableOfType(
                () -> searchProfileService.test(other, saved.id()), BusinessException.class);
        assertThat(err.errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void draftTestsDoNotPersistProfilesAndNeverLeakPlaintextKeys() {
        long owner = USER_SEQ.incrementAndGet();
        String llmKey = "sk-draft-secret-9876";
        String searchKey = "tvly-draft-secret-4321";
        when(aiEngineClient.sealKey(any()))
                .thenReturn(Map.of("ciphertext", "cipher-draft-llm", "key_hint", "sk-***9876"))
                .thenReturn(Map.of("ciphertext", "cipher-draft-search", "key_hint", "tvl***4321"));
        when(aiEngineClient.testLlmProfile(any())).thenReturn(Map.of(
                "ok", true, "latencyMs", 123, "model", "draft-model", "message", "连接成功"));
        when(aiEngineClient.testSearchProfile(any())).thenReturn(Map.of(
                "ok", false, "latencyMs", 456, "hits", 0, "message", "鉴权被拒绝，请检查 Key"));

        ConnectivityTestView llmResult = aiProfileService.testDraft(owner, new AiProfileRequest(
                "deepseek", "https://api.deepseek.com/v1", "draft-model", llmKey, true, true));
        assertThat(llmResult.ok()).isTrue();
        assertThat(llmResult.latencyMs()).isEqualTo(123L);
        assertThat(aiProfileService.list(owner)).isEmpty();

        ArgumentCaptor<Object> llmPayload = ArgumentCaptor.forClass(Object.class);
        verify(aiEngineClient).testLlmProfile(llmPayload.capture());
        assertThat(String.valueOf(llmPayload.getValue()))
                .contains("cipher-draft-llm")
                .doesNotContain(llmKey);

        ConnectivityTestView searchResult = searchProfileService.testDraft(owner, new SearchProfileRequest(
                "tavily-draft", "TAVILY", "https://api.tavily.com/search", "finance", searchKey));
        assertThat(searchResult.ok()).isFalse();
        assertThat(searchResult.message()).contains("鉴权被拒绝");
        assertThat(searchResult.message()).doesNotContain(searchKey);
        assertThat(searchProfileService.list(owner)).isEmpty();

        ArgumentCaptor<Object> searchPayload = ArgumentCaptor.forClass(Object.class);
        verify(aiEngineClient).testSearchProfile(searchPayload.capture());
        assertThat(String.valueOf(searchPayload.getValue()))
                .contains("cipher-draft-search")
                .doesNotContain(searchKey);
    }
}
