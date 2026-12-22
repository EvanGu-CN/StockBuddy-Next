package com.stockbuddy.core.research.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.domain.entity.ResearchConversation;
import com.stockbuddy.core.domain.entity.ResearchMessage;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.ResearchConversationMapper;
import com.stockbuddy.core.domain.mapper.ResearchMessageMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.research.client.AskDypStreamClient;
import com.stockbuddy.core.research.domain.ConversationDetail;
import com.stockbuddy.core.research.domain.ConversationView;
import com.stockbuddy.core.research.domain.CreateConversationRequest;
import com.stockbuddy.core.research.domain.CreateReportRequest;
import com.stockbuddy.core.research.domain.MessageView;
import com.stockbuddy.core.research.domain.ResearchReportDetail;
import com.stockbuddy.core.service.HtmlSanitizerService;
import com.stockbuddy.core.service.PointLedgerService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ask-DYP conversations (J-07): the only AI channel that streams synchronously instead of
 * going through Kafka.
 *
 * <p>Round lifecycle: {@link #startRound} validates and charges (idempotently, BYOK free)
 * and persists the user message; {@link #streamRound} forwards {@code delta}/{@code citation}
 * frames to the browser and only persists the assistant message after a {@code done} frame.
 * Any failure — upstream error, price-tier guard, dropped stream — refunds the round with an
 * idempotent key, so a retry or a lost response can never double-refund.
 */
@Service
public class AskDypService {

    private static final int MAX_HISTORY = 12;

    private final ResearchConversationMapper conversationMapper;
    private final ResearchMessageMapper messageMapper;
    private final StockMapper stockMapper;
    private final AskDypStreamClient streamClient;
    private final PointLedgerService pointLedgerService;
    private final HtmlSanitizerService sanitizer;
    private final ResearchLibraryService libraryService;
    private final ObjectMapper objectMapper;

    @Value("${stockbuddy.governance.ask-dyp-points:1}")
    private int unitPoints;

    @Value("${stockbuddy.internal.deadline-ms:60000}")
    private long deadlineMs;

    public AskDypService(ResearchConversationMapper conversationMapper,
                         ResearchMessageMapper messageMapper,
                         StockMapper stockMapper,
                         AskDypStreamClient streamClient,
                         PointLedgerService pointLedgerService,
                         HtmlSanitizerService sanitizer,
                         ResearchLibraryService libraryService,
                         ObjectMapper objectMapper) {
        this.conversationMapper = conversationMapper;
        this.messageMapper = messageMapper;
        this.stockMapper = stockMapper;
        this.streamClient = streamClient;
        this.pointLedgerService = pointLedgerService;
        this.sanitizer = sanitizer;
        this.libraryService = libraryService;
        this.objectMapper = objectMapper;
    }

    public List<ConversationView> list(Long userId) {
        return conversationMapper.selectList(new LambdaQueryWrapper<ResearchConversation>()
                        .eq(ResearchConversation::getUserId, userId)
                        .orderByDesc(ResearchConversation::getUpdatedAt)
                        .orderByDesc(ResearchConversation::getId)
                        .last("LIMIT 100"))
                .stream()
                .map(this::toView)
                .toList();
    }

    @Transactional
    public ConversationView create(Long userId, CreateConversationRequest request) {
        String market = blankToNull(request.market());
        String secid = blankToNull(request.secid());
        if ((market == null) != (secid == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "market 与 secid 必须同时提供");
        }
        if (market != null) {
            MarketValidator.validate(market, secid);
        }
        ResearchConversation conversation = new ResearchConversation();
        conversation.setUserId(userId);
        conversation.setTitle(request.title() == null || request.title().isBlank()
                ? "新对话" : request.title().trim());
        conversation.setContextMarket(market);
        conversation.setContextSecid(secid);
        conversation.setCreatedAt(LocalDateTime.now());
        conversation.setUpdatedAt(LocalDateTime.now());
        conversationMapper.insert(conversation);
        return toView(conversation);
    }

    public ConversationDetail detail(Long userId, Long conversationId) {
        ResearchConversation conversation = loadOwned(userId, conversationId);
        List<MessageView> messages = messageMapper.selectList(
                        new LambdaQueryWrapper<ResearchMessage>()
                                .eq(ResearchMessage::getConversationId, conversationId)
                                .orderByAsc(ResearchMessage::getId))
                .stream()
                .map(this::toMessageView)
                .toList();
        return new ConversationDetail(toView(conversation), messages);
    }

    @Transactional
    public void delete(Long userId, Long conversationId) {
        loadOwned(userId, conversationId);
        messageMapper.delete(new LambdaQueryWrapper<ResearchMessage>()
                .eq(ResearchMessage::getConversationId, conversationId));
        conversationMapper.deleteById(conversationId);
    }

    public void assertOwned(Long userId, Long conversationId) {
        loadOwned(userId, conversationId);
    }

    /**
     * Validates, persists the user message and charges the round in one transaction: an
     * insufficient balance must not leave an orphan question behind.
     */
    @Transactional
    public Round startRound(Long userId, Long conversationId, String question, String aiSource) {
        ResearchConversation conversation = loadOwned(userId, conversationId);
        String trimmed = question == null ? "" : question.trim();
        if (trimmed.isEmpty() || trimmed.length() > 2000) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "问题不能为空且不超过 2000 字");
        }

        List<Map<String, String>> history = new ArrayList<>();
        List<ResearchMessage> previous = messageMapper.selectList(
                new LambdaQueryWrapper<ResearchMessage>()
                        .eq(ResearchMessage::getConversationId, conversationId)
                        .orderByAsc(ResearchMessage::getId));
        for (int i = 0; i + 1 < previous.size(); i++) {
            ResearchMessage user = previous.get(i);
            ResearchMessage reply = previous.get(i + 1);
            if ("USER".equals(user.getRole()) && "ASSISTANT".equals(reply.getRole())) {
                history.add(Map.of("role", "USER", "content", user.getContentMd()));
                history.add(Map.of("role", "ASSISTANT", "content", reply.getContentMd()));
                i++;
            }
        }
        if (history.size() > MAX_HISTORY) {
            history = new ArrayList<>(history.subList(history.size() - MAX_HISTORY, history.size()));
        }

        ResearchMessage userMessage = new ResearchMessage();
        userMessage.setConversationId(conversationId);
        userMessage.setRole("USER");
        userMessage.setContentMd(trimmed);
        userMessage.setCreatedAt(LocalDateTime.now());
        messageMapper.insert(userMessage);

        String roundId = UUID.randomUUID().toString();
        boolean byok = "BYOK".equalsIgnoreCase(aiSource);
        String stockName = lookupStockName(userId, conversation.getContextMarket(), conversation.getContextSecid());
        String conversationTitle = conversation.getTitle() == null ? "" : conversation.getTitle().trim();
        if (conversationTitle.length() > 80) {
            conversationTitle = conversationTitle.substring(0, 80);
        }
        PointLedgerService.LedgerContext chargeContext = new PointLedgerService.LedgerContext(
                "问段永平", stockName, conversation.getContextMarket(), conversation.getContextSecid(),
                conversationId, null, conversationTitle);
        int charged = pointLedgerService.charge(userId, unitPoints, roundId,
                "ASK_DYP_CHARGE:" + roundId, byok, "JOB_CHARGE",
                "问段永平扣费 " + unitPoints + " 积分", chargeContext);

        conversation.setUpdatedAt(LocalDateTime.now());
        conversationMapper.updateById(conversation);

        return new Round(userId, conversationId, userMessage.getId(), roundId, charged,
                conversation.getContextMarket(), conversation.getContextSecid(), trimmed,
                List.copyOf(history), byok ? "BYOK" : "SITE", stockName, conversationTitle);
    }

    /**
     * Blocking streaming half of a round. Runs on a virtual thread; every terminal outcome is
     * reported to the browser as either a {@code done} or an {@code error} frame.
     */
    public void streamRound(Round round, EventSink sink) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user_id", round.userId());
        body.put("conversation_id", String.valueOf(round.conversationId()));
        body.put("market", round.market());
        body.put("secid", round.secid());
        body.put("stock_name", round.stockName());
        body.put("question", round.question());
        body.put("history", round.history());
        body.put("ai_source", round.aiSource());
        body.put("deadline_epoch_ms", System.currentTimeMillis() + deadlineMs);

        AtomicReference<JsonNode> donePayload = new AtomicReference<>();
        AtomicReference<JsonNode> errorPayload = new AtomicReference<>();
        try {
            streamClient.stream(body, deadlineMs, (event, data) -> {
                switch (event) {
                    case "delta", "citation" -> sink.send(event, data);
                    case "done" -> donePayload.set(parse(data));
                    case "error" -> errorPayload.set(parse(data));
                    default -> {
                        // unknown frames are ignored on purpose
                    }
                }
            });
        } catch (RuntimeException ex) {
            failRound(round, sink, "UPSTREAM_ERROR", ex.getMessage() == null ? "上游异常" : ex.getMessage());
            return;
        }

        JsonNode done = donePayload.get();
        if (done == null) {
            JsonNode error = errorPayload.get();
            String code = error == null ? "ASK_DYP_NO_TERMINAL_EVENT" : error.path("code").asText("ASK_DYP_FAILED");
            String message = error == null ? "上游未返回完成事件" : error.path("message").asText("问答失败");
            failRound(round, sink, code, message);
            return;
        }

        String content = done.path("content").asText("");
        ResearchMessage assistant = new ResearchMessage();
        assistant.setConversationId(round.conversationId());
        assistant.setRole("ASSISTANT");
        assistant.setContentMd(content);
        assistant.setSanitizedHtml(sanitizer.sanitize(content));
        assistant.setCitationsJson(done.path("citations").isMissingNode()
                ? null : done.path("citations").toString());
        assistant.setPromptTokens(intOrNull(done.path("usage").path("promptTokens")));
        assistant.setCompletionTokens(intOrNull(done.path("usage").path("completionTokens")));
        assistant.setModelName(blankToNull(done.path("modelName").asText(null)));
        assistant.setCreatedAt(LocalDateTime.now());
        messageMapper.insert(assistant);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("messageId", assistant.getId());
        payload.put("content", content);
        payload.put("citations", done.path("citations"));
        payload.put("usage", done.path("usage"));
        payload.put("modelName", assistant.getModelName());
        payload.put("promptTokens", assistant.getPromptTokens());
        payload.put("completionTokens", assistant.getCompletionTokens());
        sink.send("done", toJson(payload));
    }

    @Transactional
    public ResearchReportDetail archive(Long userId, Long conversationId, Long messageId) {
        ResearchConversation conversation = loadOwned(userId, conversationId);
        if (conversation.getContextMarket() == null || conversation.getContextSecid() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "会话未绑定公司上下文，无法归档");
        }
        ResearchMessage message;
        if (messageId == null) {
            message = messageMapper.selectOne(new LambdaQueryWrapper<ResearchMessage>()
                    .eq(ResearchMessage::getConversationId, conversationId)
                    .eq(ResearchMessage::getRole, "ASSISTANT")
                    .orderByDesc(ResearchMessage::getId)
                    .last("LIMIT 1"));
        } else {
            message = messageMapper.selectById(messageId);
            if (message == null || !conversationId.equals(message.getConversationId())) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "消息不存在");
            }
        }
        if (message == null || !"ASSISTANT".equals(message.getRole())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "没有可归档的回答");
        }
        return libraryService.create(userId, new CreateReportRequest(
                truncate(conversation.getTitle() + " · 问答结论", 200),
                truncate(message.getContentMd(), 500),
                conversation.getContextMarket(),
                conversation.getContextSecid(),
                "ASK_DYP",
                message.getContentMd(),
                message.getCitationsJson()));
    }

    // ------------------------------------------------------------------ internals

    private void failRound(Round round, EventSink sink, String code, String message) {
        boolean refunded = false;
        if (round.charged() > 0) {
            PointLedgerService.LedgerContext refundContext = new PointLedgerService.LedgerContext(
                    "问段永平", round.stockName(), round.market(), round.secid(),
                    round.conversationId(), null, round.conversationTitle());
            String reason = "PRICE_TIER_BLOCKED".equals(code)
                    ? "问段永平本轮回复未保存，已退回 " + round.charged() + " 积分"
                    : "问段永平本轮未生成回答，已退回 " + round.charged() + " 积分";
            refunded = pointLedgerService.refundJobIdempotently(round.userId(), round.roundId(),
                    round.charged(), "ASK_DYP_REFUND:" + round.roundId(), reason, refundContext);
        }
        if ("PRICE_TIER_BLOCKED".equals(code)) {
            persistBlockedNoticeIdempotently(round);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        payload.put("refunded", refunded);
        sink.send("error", toJson(payload));
    }

    private void persistBlockedNoticeIdempotently(Round round) {
        Long existing = messageMapper.selectCount(new LambdaQueryWrapper<ResearchMessage>()
                .eq(ResearchMessage::getConversationId, round.conversationId())
                .eq(ResearchMessage::getRole, "SYSTEM")
                .gt(ResearchMessage::getId, round.userMessageId()));
        if (existing != null && existing > 0) {
            return;
        }
        String notice = round.charged() > 0
                ? "本轮回复因涉及具体价格建议表述未保存，已自动退回 " + round.charged() + " 积分。"
                : "本轮回复因涉及具体价格建议表述未保存。";
        ResearchMessage systemMessage = new ResearchMessage();
        systemMessage.setConversationId(round.conversationId());
        systemMessage.setRole("SYSTEM");
        systemMessage.setContentMd(notice);
        systemMessage.setSanitizedHtml(sanitizer.sanitize(notice));
        systemMessage.setCreatedAt(LocalDateTime.now());
        messageMapper.insert(systemMessage);
    }

    private ResearchConversation loadOwned(Long userId, Long conversationId) {
        ResearchConversation conversation = conversationMapper.selectById(conversationId);
        if (conversation == null || !userId.equals(conversation.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        return conversation;
    }

    private ConversationView toView(ResearchConversation conversation) {
        Long count = messageMapper.selectCount(new LambdaQueryWrapper<ResearchMessage>()
                .eq(ResearchMessage::getConversationId, conversation.getId()));
        return new ConversationView(conversation.getId(), conversation.getTitle(),
                conversation.getContextMarket(), conversation.getContextSecid(),
                count == null ? 0 : count.intValue(),
                conversation.getCreatedAt(), conversation.getUpdatedAt());
    }

    private MessageView toMessageView(ResearchMessage message) {
        return new MessageView(message.getId(), message.getRole(), message.getContentMd(),
                message.getSanitizedHtml(), message.getCitationsJson(), message.getPromptTokens(),
                message.getCompletionTokens(), message.getModelName(), message.getCreatedAt());
    }

    private JsonNode parse(String data) {
        try {
            return objectMapper.readTree(data == null || data.isBlank() ? "{}" : data);
        } catch (JsonProcessingException ex) {
            return objectMapper.createObjectNode();
        }
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "事件序列化失败");
        }
    }

    private Integer intOrNull(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asInt();
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    /** One charged round: everything {@link #streamRound} needs, plus the refund anchor. */
    public record Round(Long userId, Long conversationId, Long userMessageId, String roundId,
                        int charged, String market, String secid, String question,
                        List<Map<String, String>> history, String aiSource,
                        String stockName, String conversationTitle) {
    }

    private String lookupStockName(Long userId, String market, String secid) {
        if (market == null || secid == null) {
            return null;
        }
        Stock stock = stockMapper.selectOne(new LambdaQueryWrapper<Stock>()
                .eq(Stock::getUserId, userId)
                .eq(Stock::getMarket, market)
                .eq(Stock::getSecid, secid)
                .eq(Stock::getDeleted, 0)
                .last("LIMIT 1"));
        return stock == null ? null : stock.getName();
    }

    /** Receives one SSE frame to forward to the browser. */
    @FunctionalInterface
    public interface EventSink {
        void send(String event, String data);
    }
}
