package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.controller.dto.AuthResponse;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.StockTarget;
import com.stockbuddy.core.controller.dto.ValuationBatchRequest;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ValuationEventConsumerTest {

    private static final AtomicInteger SECID_SEQ = new AtomicInteger(200000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthService authService;

    @Autowired
    private ValuationService valuationService;

    @Autowired
    private ValuationEventProcessor processor;

    @Autowired
    private ValuationEventConsumer consumer;

    @Autowired
    private CommonErrorHandler kafkaErrorHandler;

    @Autowired
    private PointLedgerService pointLedgerService;

    @Autowired
    private AiValuationMapper valuationMapper;

    @Autowired
    private AiTaskItemMapper taskItemMapper;

    @Autowired
    private AiBatchMapper batchMapper;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void duplicateSuccessEventIsProcessedExactlyOnce() throws Exception {
        AuthResponse auth = register();
        String secid = aSecid();
        BatchView batch = createBatch(auth, secid);
        String subTaskId = batch.items().get(0).subTaskId();
        String event = successEvent(subTaskId, batch.batchId(), auth.user().id(), secid);

        processor.process(event);
        processor.process(event);

        Long valuations = valuationMapper.selectCount(new LambdaQueryWrapper<AiValuation>()
                .eq(AiValuation::getBatchId, batch.batchId()));
        assertThat(valuations).isEqualTo(1);

        AiTaskItem item = item(subTaskId);
        assertThat(item.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(item.getResultId()).isNotNull();

        AiValuation stored = valuationMapper.selectOne(new LambdaQueryWrapper<AiValuation>()
                .eq(AiValuation::getBatchId, batch.batchId()));
        assertThat(stored.getWeightedValue()).isEqualByComparingTo("1500.000");
        assertThat(stored.getSanitizedHtml()).doesNotContain("<script>");

        AiBatch reloaded = batchMapper.selectById(batch.batchId());
        assertThat(reloaded.getStatus()).isEqualTo("DONE");
        // success must not refund
        assertThat(pointLedgerService.summary(auth.user().id()).balance()).isEqualTo(199);
    }

    @Test
    void failedEventRefundsExactlyOnceEvenWhenRedelivered() throws Exception {
        AuthResponse auth = register();
        String secid = aSecid();
        BatchView batch = createBatch(auth, secid);
        String subTaskId = batch.items().get(0).subTaskId();
        String event = failureEvent(subTaskId, batch.batchId(), auth.user().id(), secid);

        processor.process(event);
        processor.process(event);

        AiTaskItem item = item(subTaskId);
        assertThat(item.getStatus()).isEqualTo("FAILED");
        assertThat(pointLedgerService.summary(auth.user().id()).balance()).isEqualTo(200);

        long refunds = pointLedgerService.recentLedger(auth.user().id(), 20).stream()
                .filter(view -> "ITEM_REFUND".equals(view.action()))
                .count();
        assertThat(refunds).isEqualTo(1);
    }

    @Test
    void refusalPersistsEvidenceAttributionAndExposesItToTheUi() throws Exception {
        AuthResponse auth = register();
        String secid = aSecid();
        BatchView batch = createBatch(auth, secid);
        String subTaskId = batch.items().get(0).subTaskId();
        String event = refusalEvent(subTaskId, batch.batchId(), auth.user().id(), secid);
        double providerErrorsBefore = counter("stockbuddy_ai_provider_total",
                "provider", "fundamentals", "status", "ERROR");
        double refundsBefore = counter("stockbuddy_ai_refund_total", "pipeline", "valuation");
        long latencyBefore = timerCount("stockbuddy_ai_task_latency");

        processor.process(event);

        AiTaskItem item = item(subTaskId);
        assertThat(item.getStatus()).isEqualTo("FAILED");
        assertThat(item.getErrorCode()).isEqualTo("EVIDENCE_INSUFFICIENT");
        // 拒答没有估值行，证据归因必须落在子任务上，且能逐 provider 读到失败/跳过原因
        assertThat(item.getEvidenceReportJson())
                .contains("\"fundamentals\"").contains("RemoteProtocolError")
                .contains("\"tavily\"").contains("no_api_key");
        assertThat(pointLedgerService.summary(auth.user().id()).balance()).isEqualTo(200);
        // O-04：证据 provider 错误、退款与任务延迟都要进入 Prometheus 指标
        assertThat(counter("stockbuddy_ai_provider_total",
                "provider", "fundamentals", "status", "ERROR")).isEqualTo(providerErrorsBefore + 1);
        assertThat(counter("stockbuddy_ai_refund_total", "pipeline", "valuation"))
                .isEqualTo(refundsBefore + 1);
        assertThat(timerCount("stockbuddy_ai_task_latency")).isEqualTo(latencyBefore + 1);
        DistributionSummary evidence = meterRegistry.find("stockbuddy_ai_evidence_items").summary();
        assertThat(evidence).isNotNull();
        assertThat(evidence.count()).isGreaterThanOrEqualTo(1);

        mockMvc.perform(get("/api/v2/batches/{id}", batch.batchId())
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].errorCode").value("EVIDENCE_INSUFFICIENT"))
                .andExpect(jsonPath("$.data.items[0].evidenceReportJson",
                        containsString("RemoteProtocolError")));
    }

    @Test
    void sseStreamRequiresAuthAndStartsAsyncStream() throws Exception {
        AuthResponse auth = register();
        BatchView batch = createBatch(auth, aSecid());

        mockMvc.perform(get("/api/v2/batches/{id}/stream", batch.batchId()))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v2/batches/{id}/stream", batch.batchId())
                        .header("Authorization", "Bearer " + auth.token()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted());
    }

    @Test
    void leaderSuccessFansOutClonedValuationAndFinalizesFollowerBatch() throws Exception {
        AuthResponse userA = register();
        AuthResponse userB = register();
        String secid = aSecid();

        BatchView leaderBatch = createBatch(userA, secid);
        BatchView followerBatch = createBatch(userB, secid);
        assertThat(leaderBatch.items().get(0).singleflightRole()).isEqualTo("LEADER");
        assertThat(followerBatch.items().get(0).singleflightRole()).isEqualTo("FOLLOWER");

        String leaderSubTaskId = leaderBatch.items().get(0).subTaskId();
        String followerSubTaskId = followerBatch.items().get(0).subTaskId();
        String event = successEvent(leaderSubTaskId, leaderBatch.batchId(), userA.user().id(), secid);

        processor.process(event);

        AiTaskItem leaderItem = item(leaderSubTaskId);
        AiTaskItem followerItem = item(followerSubTaskId);
        assertThat(followerItem.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(followerItem.getDegraded()).isZero();
        assertThat(followerItem.getCacheHit()).isEqualTo(1);
        assertThat(followerItem.getResultId()).isNotNull();
        assertThat(followerItem.getResultId()).isNotEqualTo(leaderItem.getResultId());

        AiValuation followerValuation = valuationMapper.selectById(followerItem.getResultId());
        assertThat(followerValuation.getUserId()).isEqualTo(userB.user().id());
        assertThat(followerValuation.getBatchId()).isEqualTo(followerBatch.batchId());

        AiBatch closedFollowerBatch = batchMapper.selectById(followerBatch.batchId());
        assertThat(closedFollowerBatch.getStatus()).isEqualTo("DONE");
        assertThat(closedFollowerBatch.getSuccessCount()).isEqualTo(1);

        // User B owns the cloned valuation; User A gets 404 on User B's cloned ID.
        mockMvc.perform(get("/api/v2/research/reports/valuation/{id}", followerItem.getResultId())
                        .header("Authorization", "Bearer " + userB.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.weightedValue").value(1500.0));

        mockMvc.perform(get("/api/v2/research/reports/valuation/{id}", followerItem.getResultId())
                        .header("Authorization", "Bearer " + userA.token()))
                .andExpect(status().isNotFound());
    }

    @Test
    void consumerRethrowsPoisonPillWithoutAckAndErrorHandlerConfigured() {
        ConsumerRecord<String, String> record = new ConsumerRecord<>(
                "stockbuddy.ai.task.event", 0, 0L, "batch-poison", "{not-valid-json");
        Acknowledgment ack = Mockito.mock(Acknowledgment.class);

        assertThatThrownBy(() -> consumer.onEvent(record, ack))
                .isInstanceOf(IllegalArgumentException.class);
        Mockito.verifyNoInteractions(ack);

        // Verify DefaultErrorHandler routes non-retryable IllegalArgumentException directly to DLQ topic
        assertThat(kafkaErrorHandler).isNotNull();
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> mockTemplate = Mockito.mock(KafkaTemplate.class);
        Mockito.when(mockTemplate.send(Mockito.any(ProducerRecord.class)))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        com.stockbuddy.core.config.KafkaConfig cfg = new com.stockbuddy.core.config.KafkaConfig();
        ReflectionTestUtils.setField(cfg, "dlqTopic", "stockbuddy.ai.task.dlq");
        CommonErrorHandler handler = cfg.kafkaErrorHandler(mockTemplate);

        Consumer<?, ?> mockConsumer = Mockito.mock(Consumer.class);
        MessageListenerContainer container = Mockito.mock(MessageListenerContainer.class);
        handler.handleOne(new IllegalArgumentException("bad json"), record, mockConsumer, container);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        Mockito.verify(mockTemplate).send(captor.capture());
        assertThat(captor.getValue().topic()).isEqualTo("stockbuddy.ai.task.dlq");
        assertThat(captor.getValue().value()).isEqualTo("{not-valid-json");
    }

    private AiTaskItem item(String subTaskId) {
        return taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getSubTaskId, subTaskId));
    }

    private AuthResponse register() {
        return authService.register("v_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                "secret123");
    }

    private BatchView createBatch(AuthResponse auth, String secid) {
        return valuationService.createBatch(auth.user().id(), new ValuationBatchRequest(
                List.of(new StockTarget("A_SHARE", secid, "贵州茅台", null)), "SITE"));
    }

    private String successEvent(String subTaskId, String batchId, Long userId, String secid) throws Exception {
        Map<String, Object> valuation = new LinkedHashMap<>();
        valuation.put("company", "贵州茅台");
        valuation.put("currency", "CNY");
        valuation.put("data_as_of", "2025-12-31");
        valuation.put("scenarios", List.of(
                Map.of("name", "bear", "value", 1200, "probability", 25, "rationale", "下滑"),
                Map.of("name", "base", "value", 1500, "probability", 50, "rationale", "稳健"),
                Map.of("name", "bull", "value", 1800, "probability", 25, "rationale", "提价")));
        valuation.put("weighted_value", 1500.0);
        valuation.put("uncertainty", "MEDIUM");
        valuation.put("citations", List.of(Map.of("chunk_uid", "c1")));

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("subTaskId", subTaskId);
        event.put("batchId", batchId);
        event.put("userId", userId);
        event.put("market", "A_SHARE");
        event.put("secid", secid);
        event.put("stockName", "贵州茅台");
        event.put("status", "SUCCEEDED");
        event.put("structureStatus", "OK");
        event.put("engineVersion", "v2.0.0");
        event.put("valuation", valuation);
        event.put("fullReportMd", "<script>alert(1)</script><p>合法内容</p>");
        event.put("citations", List.of(Map.of("chunk_uid", "c1")));
        event.put("modelUsed", "test-model");
        event.put("promptTokens", 120);
        event.put("completionTokens", 60);
        event.put("latencyMs", 900);
        event.put("repairAttempts", 0);
        return objectMapper.writeValueAsString(event);
    }

    private String failureEvent(String subTaskId, String batchId, Long userId, String secid) throws Exception {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("subTaskId", subTaskId);
        event.put("batchId", batchId);
        event.put("userId", userId);
        event.put("market", "A_SHARE");
        event.put("secid", secid);
        event.put("stockName", "贵州茅台");
        event.put("status", "FAILED");
        event.put("errorCode", "LLM_ERROR");
        event.put("errorMessage", "upstream down");
        return objectMapper.writeValueAsString(event);
    }

    private String refusalEvent(String subTaskId, String batchId, Long userId, String secid) throws Exception {
        Map<String, Object> providers = new LinkedHashMap<>();
        providers.put("rag", Map.of("items", 0, "hits", 0, "elapsedMs", 7));
        providers.put("fundamentals", Map.of("error", "RemoteProtocolError", "items", 0, "elapsedMs", 1203));
        providers.put("announcement", Map.of("skipped", "unsupported_market"));
        providers.put("tavily", Map.of("skipped", "no_api_key"));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("total", 0);
        report.put("candidates", 0);
        report.put("counts", Map.of());
        report.put("errors", List.of("fundamentals:RemoteProtocolError"));
        report.put("skipped", List.of("announcement:unsupported_market", "tavily:no_api_key"));
        report.put("degraded", true);
        report.put("providers", providers);
        report.put("elapsedMs", 1500);

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("subTaskId", subTaskId);
        event.put("batchId", batchId);
        event.put("userId", userId);
        event.put("market", "A_SHARE");
        event.put("secid", secid);
        event.put("stockName", "贵州茅台");
        event.put("status", "FAILED");
        event.put("errorCode", "EVIDENCE_INSUFFICIENT");
        event.put("errorMessage", "Stage 1 无有效证据，拒绝生成估值");
        event.put("latencyMs", 1500);
        event.put("evidenceReport", report);
        return objectMapper.writeValueAsString(event);
    }

    private double counter(String name, String... tags) {
        Counter counter = meterRegistry.find(name).tags(tags).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private long timerCount(String name) {
        return meterRegistry.find(name).timers().stream().mapToLong(Timer::count).sum();
    }

    private String aSecid() {
        int n = 600000 + Math.abs(SECID_SEQ.incrementAndGet() % 300000);
        return "1." + n;
    }
}
