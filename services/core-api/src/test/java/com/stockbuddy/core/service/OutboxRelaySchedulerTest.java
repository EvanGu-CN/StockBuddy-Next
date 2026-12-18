package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class OutboxRelaySchedulerTest {

    @Autowired
    private OutboxRelayScheduler outboxRelayScheduler;

    @Autowired
    private AiBatchMapper batchMapper;

    @Autowired
    private AiTaskItemMapper taskItemMapper;

    @Autowired
    private AiOutboxEventMapper outboxMapper;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private KafkaTemplate<String, String> kafkaTemplate;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void brokerAckMovesTaskItemToDispatched() throws Exception {
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String batchId = "batch-" + suffix;
        String subTaskId = "st-" + suffix;

        AiBatch batch = new AiBatch();
        batch.setBatchId(batchId);
        batch.setUserId(600000L);
        batch.setBatchType("VALUATION");
        batch.setStatus("RUNNING");
        batch.setAiSource("SITE");
        batch.setTotalCount(1);
        batch.setSuccessCount(0);
        batch.setFailedCount(0);
        batch.setPointsCharged(1);
        batchMapper.insert(batch);

        AiTaskItem item = new AiTaskItem();
        item.setSubTaskId(subTaskId);
        item.setBatchId(batchId);
        item.setUserId(600000L);
        item.setStockName("测试标的");
        item.setMarket("A_SHARE");
        item.setSecid("1.600519");
        item.setStatus("PENDING");
        item.setSingleflightRole("LEADER");
        item.setCacheHit(0);
        item.setDegraded(0);
        item.setRepairAttempts(0);
        item.setUnitPoints(1);
        item.setRefunded(0);
        taskItemMapper.insert(item);

        AiOutboxEvent event = new AiOutboxEvent();
        event.setEventId("evt-" + suffix);
        event.setAggregateId(batchId);
        event.setTopic("stockbuddy.ai.task.dispatch");
        event.setMessageKey("A_SHARE:1.600519");
        event.setTraceId("trace-" + suffix);
        event.setPayloadJson(objectMapper.writeValueAsString(Map.of("subTaskId", subTaskId, "batchId", batchId)));
        event.setStatus("NEW");
        event.setRetryCount(0);
        event.setNextRetryAt(LocalDateTime.now().minusSeconds(1));
        outboxMapper.insert(event);

        int sent = outboxRelayScheduler.relayOnce();

        // other test classes may leave NEW outbox rows in the shared H2 schema,
        // so assert this event was relayed instead of an exact global count
        assertThat(sent).isGreaterThanOrEqualTo(1);
        AiTaskItem reloaded = taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getSubTaskId, subTaskId));
        assertThat(reloaded.getStatus()).isEqualTo("DISPATCHED");
        assertThat(reloaded.getDispatchedAt()).isNotNull();

        AiOutboxEvent reloadedEvent = outboxMapper.selectOne(new LambdaQueryWrapper<AiOutboxEvent>()
                .eq(AiOutboxEvent::getEventId, event.getEventId()));
        assertThat(reloadedEvent.getStatus()).isEqualTo("SENT");
    }

    @Test
    void concurrentRelayDispatchesEachEventOnlyOnce() throws Exception {
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> CompletableFuture.completedFuture(null));

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String batchId = "batch-conc-" + suffix;
        String subTaskId = "st-conc-" + suffix;
        String messageKey = "A_SHARE:conc-" + suffix;
        String payloadJson = objectMapper.writeValueAsString(Map.of("subTaskId", subTaskId, "batchId", batchId));

        AiBatch batch = new AiBatch();
        batch.setBatchId(batchId);
        batch.setUserId(600001L);
        batch.setBatchType("VALUATION");
        batch.setStatus("RUNNING");
        batch.setAiSource("SITE");
        batch.setTotalCount(1);
        batch.setSuccessCount(0);
        batch.setFailedCount(0);
        batch.setPointsCharged(1);
        batchMapper.insert(batch);

        AiTaskItem item = new AiTaskItem();
        item.setSubTaskId(subTaskId);
        item.setBatchId(batchId);
        item.setUserId(600001L);
        item.setStockName("并发测试标的");
        item.setMarket("A_SHARE");
        item.setSecid("1.600519");
        item.setStatus("PENDING");
        item.setSingleflightRole("LEADER");
        item.setCacheHit(0);
        item.setDegraded(0);
        item.setRepairAttempts(0);
        item.setUnitPoints(1);
        item.setRefunded(0);
        taskItemMapper.insert(item);

        AiOutboxEvent event = new AiOutboxEvent();
        event.setEventId("evt-conc-" + suffix);
        event.setAggregateId(batchId);
        event.setTopic("stockbuddy.ai.task.dispatch");
        event.setMessageKey(messageKey);
        event.setTraceId("trace-conc-" + suffix);
        event.setPayloadJson(payloadJson);
        event.setStatus("NEW");
        event.setRetryCount(0);
        event.setNextRetryAt(LocalDateTime.now().minusSeconds(1));
        outboxMapper.insert(event);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return outboxRelayScheduler.relayOnce();
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        verify(kafkaTemplate, times(1))
                .send(eq("stockbuddy.ai.task.dispatch"), eq(messageKey), eq(payloadJson));

        AiTaskItem reloaded = taskItemMapper.selectOne(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getSubTaskId, subTaskId));
        assertThat(reloaded.getStatus()).isEqualTo("DISPATCHED");

        AiOutboxEvent reloadedEvent = outboxMapper.selectOne(new LambdaQueryWrapper<AiOutboxEvent>()
                .eq(AiOutboxEvent::getEventId, event.getEventId()));
        assertThat(reloadedEvent.getStatus()).isEqualTo("SENT");
    }
}
