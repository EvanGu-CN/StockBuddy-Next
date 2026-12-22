package com.stockbuddy.core.research;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.entity.ResearchMessage;
import com.stockbuddy.core.domain.mapper.ResearchMessageMapper;
import com.stockbuddy.core.domain.mapper.UserMapper;
import com.stockbuddy.core.research.client.AskDypStreamClient;
import com.stockbuddy.core.research.service.AskDypService;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * J-07 Ask-DYP: conversation isolation, per-round charge/refund, real token accounting,
 * price-tier guard failure and archiving into the research library.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AskDypControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AskDypService askDypService;

    @Autowired
    private ResearchMessageMapper messageMapper;

    @Autowired
    private UserMapper userMapper;

    @MockBean
    private AskDypStreamClient streamClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void resetUpstream() {
        reset(streamClient);
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/research/conversations")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v2/research/conversations/1/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"x\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void conversationsArePrivateAndContextIsValidated() throws Exception {
        Auth owner = registerAndLogin();
        MvcResult created = mockMvc.perform(post("/api/v2/research/conversations")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "中国平安长期主义",
                                "market", "A_SHARE",
                                "secid", "1.601318"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contextMarket").value("A_SHARE"))
                .andExpect(jsonPath("$.data.contextSecid").value("1.601318"))
                .andReturn();
        long conversationId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        Auth other = registerAndLogin();
        mockMvc.perform(get("/api/v2/research/conversations/" + conversationId)
                        .header("Authorization", "Bearer " + other.token()))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/research/conversations/" + conversationId)
                        .header("Authorization", "Bearer " + other.token()))
                .andExpect(status().isNotFound());

        // market without secid is rejected: an unbound context is explicit, never guessed
        mockMvc.perform(post("/api/v2/research/conversations")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"market\":\"A_SHARE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void successfulRoundPersistsBothMessagesWithRealUsageAndChargesOnce() throws Exception {
        Auth auth = registerAndLogin();
        Long userId = userIdOf(auth.username());
        Long conversationId = createConversation(auth.token(), "A_SHARE", "1.601318");

        stubStream("{\"content\":\"护城河\"}", "{\"chunkUid\":\"c-1\"}",
                "{\"content\":\"护城河稳固\",\"citations\":[{\"chunkUid\":\"c-1\"}],"
                        + "\"usage\":{\"promptTokens\":11,\"completionTokens\":22},"
                        + "\"modelName\":\"deepseek-chat\"}");

        AskDypService.Round round = askDypService.startRound(userId, conversationId, "护城河怎么看？", "SITE");
        assertThat(round.charged()).isEqualTo(1);

        List<String> frames = new ArrayList<>();
        askDypService.streamRound(round, (event, data) -> frames.add(event + "|" + data));

        assertThat(frames).hasSize(3);
        assertThat(frames.get(0)).startsWith("delta|");
        assertThat(frames.get(1)).startsWith("citation|");
        assertThat(frames.get(2)).startsWith("done|");
        JsonNode done = objectMapper.readTree(frames.get(2).substring("done|".length()));
        assertThat(done.path("messageId").asLong()).isPositive();
        assertThat(done.path("completionTokens").asInt()).isEqualTo(22);

        List<ResearchMessage> messages = messagesOf(conversationId);
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).getRole()).isEqualTo("USER");
        ResearchMessage assistant = messages.get(1);
        assertThat(assistant.getRole()).isEqualTo("ASSISTANT");
        assertThat(assistant.getContentMd()).isEqualTo("护城河稳固");
        assertThat(assistant.getPromptTokens()).isEqualTo(11);
        assertThat(assistant.getCompletionTokens()).isEqualTo(22);
        assertThat(assistant.getModelName()).isEqualTo("deepseek-chat");
        assertThat(assistant.getSanitizedHtml()).contains("护城河稳固");

        // the Python call is scoped to the conversation context
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(streamClient).stream(body.capture(), anyLong(), any());
        JsonNode sent = objectMapper.readTree(objectMapper.writeValueAsString(body.getValue()));
        assertThat(sent.path("market").asText()).isEqualTo("A_SHARE");
        assertThat(sent.path("secid").asText()).isEqualTo("1.601318");
        assertThat(sent.path("question").asText()).isEqualTo("护城河怎么看？");

        assertThat(balance(auth.token())).isEqualTo(199);
    }

    @Test
    void priceTierGuardFailureRefundsTheRoundIdempotently() throws Exception {
        Auth auth = registerAndLogin();
        Long userId = userIdOf(auth.username());
        Long conversationId = createConversation(auth.token(), "A_SHARE", "1.601318");

        stubStream("{\"content\":\"建议买入价\"}", null,
                null, "{\"code\":\"PRICE_TIER_BLOCKED\",\"message\":\"包含具体买卖档位\"}");

        AskDypService.Round round = askDypService.startRound(userId, conversationId, "给个买点", "SITE");
        List<String> frames = new ArrayList<>();
        askDypService.streamRound(round, (event, data) -> frames.add(event + "|" + data));

        assertThat(frames).hasSize(2);
        assertThat(frames.get(0)).startsWith("delta|");
        assertThat(frames.get(1)).startsWith("error|");
        JsonNode error = objectMapper.readTree(frames.get(1).substring("error|".length()));
        assertThat(error.path("code").asText()).isEqualTo("PRICE_TIER_BLOCKED");
        assertThat(error.path("refunded").asBoolean()).isTrue();

        // the question and an idempotent SYSTEM notice survive; no assistant answer is stored
        List<ResearchMessage> messages = messagesOf(conversationId);
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).getRole()).isEqualTo("USER");
        assertThat(messages.get(1).getRole()).isEqualTo("SYSTEM");
        assertThat(messages.get(1).getContentMd())
                .contains("未保存")
                .contains("已自动退回 1 积分")
                .doesNotContain("PRICE_TIER_BLOCKED")
                .doesNotContain("建议买入价");
        assertThat(messages).noneMatch(m -> "ASSISTANT".equals(m.getRole()));
        assertThat(balance(auth.token())).isEqualTo(200);

        // replaying the same round must not refund twice or duplicate the SYSTEM notice
        List<String> replay = new ArrayList<>();
        askDypService.streamRound(round, (event, data) -> replay.add(event + "|" + data));
        assertThat(replay).hasSize(2);
        JsonNode replayedError = objectMapper.readTree(replay.get(1).substring("error|".length()));
        assertThat(replayedError.path("refunded").asBoolean()).isFalse();
        assertThat(messagesOf(conversationId)).hasSize(2);
        assertThat(balance(auth.token())).isEqualTo(200);
    }

    @Test
    void blockedRoundIsExcludedFromSubsequentLlmHistory() throws Exception {
        Auth auth = registerAndLogin();
        Long userId = userIdOf(auth.username());
        Long conversationId = createConversation(auth.token(), "A_SHARE", "1.601318");

        // Round 1 completes normally (USER + ASSISTANT)
        stubStream(null, null, "{\"content\":\"护城河来自综合金融生态\",\"citations\":[],"
                + "\"usage\":{\"promptTokens\":5,\"completionTokens\":8},\"modelName\":\"m\"}");
        AskDypService.Round r1 = askDypService.startRound(userId, conversationId, "护城河？", "SITE");
        askDypService.streamRound(r1, (event, data) -> {
        });

        // Round 2 is blocked by price-tier guard (USER + SYSTEM)
        reset(streamClient);
        stubStream("{\"content\":\"建议买入价 50 元\"}", null, null,
                "{\"code\":\"PRICE_TIER_BLOCKED\",\"message\":\"包含具体买卖档位\"}");
        AskDypService.Round r2 = askDypService.startRound(userId, conversationId, "给个买点？", "SITE");
        askDypService.streamRound(r2, (event, data) -> {
        });

        // Round 3 should only send Round 1's completed [USER, ASSISTANT] pair in history
        reset(streamClient);
        stubStream(null, null, "{\"content\":\"继续分析商业模式\",\"citations\":[],"
                + "\"usage\":{\"promptTokens\":6,\"completionTokens\":9},\"modelName\":\"m\"}");
        AskDypService.Round r3 = askDypService.startRound(userId, conversationId, "商业模式呢？", "SITE");
        askDypService.streamRound(r3, (event, data) -> {
        });

        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        org.mockito.Mockito.verify(streamClient).stream(body.capture(), anyLong(), any());
        JsonNode sent = objectMapper.readTree(objectMapper.writeValueAsString(body.getValue()));
        JsonNode history = sent.path("history");
        assertThat(history).hasSize(2);
        assertThat(history.get(0).path("role").asText()).isEqualTo("USER");
        assertThat(history.get(0).path("content").asText()).isEqualTo("护城河？");
        assertThat(history.get(1).path("role").asText()).isEqualTo("ASSISTANT");
        assertThat(history.get(1).path("content").asText()).isEqualTo("护城河来自综合金融生态");
    }

    @Test
    void upstreamFailureRefundsAndReportsAnErrorFrame() throws Exception {
        Auth auth = registerAndLogin();
        Long userId = userIdOf(auth.username());
        Long conversationId = createConversation(auth.token(), "HK_STOCK", "116.00700");
        doThrow(new RuntimeException("connection reset"))
                .when(streamClient).stream(any(), anyLong(), any());

        AskDypService.Round round = askDypService.startRound(userId, conversationId, "怎么看", "SITE");
        List<String> frames = new ArrayList<>();
        askDypService.streamRound(round, (event, data) -> frames.add(event + "|" + data));

        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).startsWith("error|");
        assertThat(balance(auth.token())).isEqualTo(200);
    }

    @Test
    void byokRoundIsNeverCharged() throws Exception {
        Auth auth = registerAndLogin();
        Long userId = userIdOf(auth.username());
        Long conversationId = createConversation(auth.token(), "A_SHARE", "1.601318");
        stubStream(null, null, "{\"content\":\"回答\",\"citations\":[],"
                + "\"usage\":{\"promptTokens\":1,\"completionTokens\":1},\"modelName\":\"m\"}");

        AskDypService.Round round = askDypService.startRound(userId, conversationId, "问题", "BYOK");
        assertThat(round.charged()).isZero();
        askDypService.streamRound(round, (event, data) -> {
        });
        assertThat(balance(auth.token())).isEqualTo(200);
    }

    @Test
    void answerCanBeArchivedIntoTheResearchLibrary() throws Exception {
        Auth auth = registerAndLogin();
        Long userId = userIdOf(auth.username());
        Long conversationId = createConversation(auth.token(), "A_SHARE", "1.601318");
        stubStream(null, null, "{\"content\":\"长期主义回答\",\"citations\":[],"
                + "\"usage\":{\"promptTokens\":3,\"completionTokens\":4},\"modelName\":\"m\"}");

        AskDypService.Round round = askDypService.startRound(userId, conversationId, "长期怎么看", "SITE");
        askDypService.streamRound(round, (event, data) -> {
        });

        mockMvc.perform(post("/api/v2/research/conversations/" + conversationId + "/archive")
                        .header("Authorization", "Bearer " + auth.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceType").value("ASK_DYP"))
                .andExpect(jsonPath("$.data.market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.currentRevisionNo").value(1));

        mockMvc.perform(get("/api/v2/research/reports?sourceType=ASK_DYP")
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].sourceType").value("ASK_DYP"));
    }

    // ------------------------------------------------------------------ helpers

    private void stubStream(String delta, String citation, String done, String error) {
        doAnswer(invocation -> {
            AskDypStreamClient.EventSink sink = invocation.getArgument(2);
            if (delta != null) {
                sink.onEvent("delta", delta);
            }
            if (citation != null) {
                sink.onEvent("citation", citation);
            }
            if (done != null) {
                sink.onEvent("done", done);
            }
            if (error != null) {
                sink.onEvent("error", error);
            }
            return null;
        }).when(streamClient).stream(any(), anyLong(), any());
    }

    private void stubStream(String delta, String citation, String done) {
        stubStream(delta, citation, done, null);
    }

    private List<ResearchMessage> messagesOf(Long conversationId) {
        return messageMapper.selectList(new LambdaQueryWrapper<ResearchMessage>()
                .eq(ResearchMessage::getConversationId, conversationId)
                .orderByAsc(ResearchMessage::getId));
    }

    private int balance(String token) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v2/points")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("balance").asInt();
    }

    private Long createConversation(String token, String market, String secid) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v2/research/conversations")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "对话", "market", market, "secid", secid))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private Long userIdOf(String username) {
        return userMapper.selectOne(new LambdaQueryWrapper<com.stockbuddy.core.domain.entity.User>()
                .eq(com.stockbuddy.core.domain.entity.User::getUsername, username)).getId();
    }

    private Auth registerAndLogin() throws Exception {
        String username = "ask_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        return new Auth(objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText(), username);
    }

    private record Auth(String token, String username) {
    }
}
