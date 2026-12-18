package com.stockbuddy.core.platform;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.entity.AiJobStep;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import com.stockbuddy.core.domain.entity.HoldingHealthReport;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import com.stockbuddy.core.domain.mapper.AiJobStepMapper;
import com.stockbuddy.core.domain.mapper.AiOutboxEventMapper;
import com.stockbuddy.core.domain.mapper.HoldingHealthReportMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import com.stockbuddy.core.platform.domain.HealthRunRequest;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.platform.service.JobEventConsumer;
import com.stockbuddy.core.platform.service.JobOrchestrationService;
import com.stockbuddy.core.platform.service.JobReconcileScheduler;
import com.stockbuddy.core.platform.service.PortfolioHealthService;
import com.stockbuddy.core.portfolio.domain.CashUpdateRequest;
import com.stockbuddy.core.portfolio.domain.HoldingUpsertRequest;
import com.stockbuddy.core.portfolio.service.PortfolioService;
import com.stockbuddy.core.service.PointLedgerService;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * H-05: job charge/idempotency, cancel refund, heartbeat timeout and report persistence.
 */
@SpringBootTest
@ActiveProfiles("test")
class JobOrchestrationServiceTest {

    private static final AtomicLong USER_SEQ = new AtomicLong(710000);

    @Autowired
    private JobOrchestrationService jobService;

    @Autowired
    private JobEventConsumer eventConsumer;

    @Autowired
    private JobReconcileScheduler reconcileScheduler;

    @Autowired
    private PortfolioHealthService healthService;

    @Autowired
    private PortfolioService portfolioService;

    @Autowired
    private PointLedgerService pointLedgerService;

    @Autowired
    private ConcurrencySlotManager slotManager;

    @Autowired
    private AiJobMapper jobMapper;

    @Autowired
    private AiJobStepMapper stepMapper;

    @Autowired
    private AiOutboxEventMapper outboxMapper;

    @Autowired
    private HoldingHealthReportMapper reportMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void resetUpstream() {
        reset(aiEngineClient);
    }

    @Test
    void jobChargeIsIdempotentAndQueuedCancelRefunds() {
        long userId = USER_SEQ.incrementAndGet();
        String key = "idem-" + UUID.randomUUID();
        JobView job = jobService.createJob(userId, "HOLDING_HEALTH", Map.of("snapshot", Map.of()),
                "SITE", key, 2, 6);

        assertThat(job.status()).isEqualTo("QUEUED");
        assertThat(job.pointsCharged()).isEqualTo(2);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(198);
        assertThat(slotManager.current(userId)).isEqualTo(1);
        assertThat(outboxMapper.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AiOutboxEvent>()
                .eq(AiOutboxEvent::getAggregateId, job.jobId()))).isEqualTo(1);

        JobView duplicate = jobService.createJob(userId, "HOLDING_HEALTH", Map.of("snapshot", Map.of()),
                "SITE", key, 2, 6);
        assertThat(duplicate.jobId()).isEqualTo(job.jobId());
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(198);
        assertThat(slotManager.current(userId)).isEqualTo(1);

        jobService.cancel(userId, job.jobId());
        AiJob cancelled = jobMapper.selectById(job.jobId());
        assertThat(cancelled.getStatus()).isEqualTo("CANCELLED");
        assertThat(cancelled.getPointsCharged()).isZero();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
        assertThat(slotManager.current(userId)).isZero();
    }

    @Test
    void byokJobIsNeverCharged() {
        long userId = USER_SEQ.incrementAndGet();
        JobView job = jobService.createJob(userId, "HOLDING_HEALTH", Map.of("snapshot", Map.of()),
                "BYOK", "byok-" + UUID.randomUUID(), 2, 6);

        assertThat(job.pointsCharged()).isZero();
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
        jobService.cancel(userId, job.jobId());
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
    }

    @Test
    void heartbeatTimeoutMarksErrorAndRefunds() {
        long userId = USER_SEQ.incrementAndGet();
        JobView job = jobService.createJob(userId, "HOLDING_HEALTH", Map.of("snapshot", Map.of()),
                "SITE", "stale-" + UUID.randomUUID(), 2, 6);
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(198);

        jdbcTemplate.update("UPDATE ai_jobs SET status = 'RUNNING', started_at ="
                + " TIMESTAMPADD(SECOND, -120, CURRENT_TIMESTAMP), heartbeat_at ="
                + " TIMESTAMPADD(SECOND, -120, CURRENT_TIMESTAMP) WHERE job_id = ?", job.jobId());
        int changed = reconcileScheduler.reconcileOnce();

        assertThat(changed).isGreaterThanOrEqualTo(1);
        AiJob reconciled = jobMapper.selectById(job.jobId());
        assertThat(reconciled.getStatus()).isEqualTo("ERROR");
        assertThat(reconciled.getErrorCode()).isEqualTo("JOB_HEARTBEAT_TIMEOUT");
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
        assertThat(slotManager.current(userId)).isZero();
    }

    @Test
    void runningProgressUpsertsStepsAndDonePersistsReport() {
        stubQuote("12.00");
        long userId = USER_SEQ.incrementAndGet();
        portfolioService.saveCash(userId, new CashUpdateRequest("CNY", new BigDecimal("10000")));
        portfolioService.createHolding(userId, new HoldingUpsertRequest(null, "中国平安",
                "A_SHARE", "1.601318", "CNY", new BigDecimal("100"), new BigDecimal("10"), null));

        JobView job = healthService.submit(userId, new HealthRunRequest("SITE", null),
                "health-" + UUID.randomUUID());
        assertThat(job.jobType()).isEqualTo("HOLDING_HEALTH");
        assertThat(job.pointsCharged()).isEqualTo(2);

        Map<String, Object> running = new LinkedHashMap<>();
        running.put("jobId", job.jobId());
        running.put("jobType", "HOLDING_HEALTH");
        running.put("status", "RUNNING");
        running.put("progress", Map.of("current", 1, "total", 6, "text", "集中度分析"));
        running.put("step", Map.of("stepNo", 1, "stepKey", "concentration",
                "status", "DONE", "output", Map.of("top1", 100)));
        eventConsumer.process(toJson(running));

        AiJob afterRunning = jobMapper.selectById(job.jobId());
        assertThat(afterRunning.getStatus()).isEqualTo("RUNNING");
        assertThat(afterRunning.getProgressCurrent()).isEqualTo(1);
        assertThat(afterRunning.getHeartbeatAt()).isNotNull();
        List<AiJobStep> steps = stepMapper.selectByJob(job.jobId());
        assertThat(steps).hasSize(1);
        assertThat(steps.get(0).getStepKey()).isEqualTo("concentration");
        assertThat(steps.get(0).getStatus()).isEqualTo("DONE");

        Map<String, Object> done = new LinkedHashMap<>();
        done.put("jobId", job.jobId());
        done.put("jobType", "HOLDING_HEALTH");
        done.put("status", "DONE");
        done.put("progress", Map.of("current", 6, "total", 6, "text", "体检完成"));
        done.put("result", Map.of(
                "reportMarkdown", "# 持仓体检\n\n集中度：Top1 100%。",
                "snapshot", Map.of("currencies", List.of()),
                "modelName", "test-model",
                "promptVersion", "holding-health-v1"));
        eventConsumer.process(toJson(done));

        AiJob finished = jobMapper.selectById(job.jobId());
        assertThat(finished.getStatus()).isEqualTo("DONE");
        assertThat(finished.getResultType()).isEqualTo("HOLDING_HEALTH_REPORT");
        assertThat(finished.getResultId()).isNotBlank();
        HoldingHealthReport report = reportMapper.selectById(Long.valueOf(finished.getResultId()));
        assertThat(report.getUserId()).isEqualTo(userId);
        assertThat(report.getReportMarkdown()).contains("集中度");
        assertThat(report.getSanitizedHtml()).contains("持仓体检");
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(198);
        assertThat(slotManager.current(userId)).isZero();
        assertThat(healthService.reports(userId, 10)).hasSize(1);
    }

    @Test
    void cancelledRunningJobRefundsOnNextEvent() {
        long userId = USER_SEQ.incrementAndGet();
        JobView job = jobService.createJob(userId, "HOLDING_HEALTH", Map.of("snapshot", Map.of()),
                "SITE", "runtime-cancel-" + UUID.randomUUID(), 2, 6);
        jdbcTemplate.update("UPDATE ai_jobs SET status = 'RUNNING', started_at = CURRENT_TIMESTAMP,"
                + " heartbeat_at = CURRENT_TIMESTAMP WHERE job_id = ?", job.jobId());

        jobService.cancel(userId, job.jobId());
        assertThat(jobMapper.selectById(job.jobId()).getStatus()).isEqualTo("CANCELLING");

        Map<String, Object> event = Map.of(
                "jobId", job.jobId(),
                "jobType", "HOLDING_HEALTH",
                "status", "DONE",
                "progress", Map.of("current", 3, "total", 6));
        eventConsumer.process(toJson(event));

        AiJob cancelled = jobMapper.selectById(job.jobId());
        assertThat(cancelled.getStatus()).isEqualTo("CANCELLED");
        assertThat(pointLedgerService.summary(userId).balance()).isEqualTo(200);
        assertThat(slotManager.current(userId)).isZero();
    }

    @Test
    void healthSubmissionRequiresHoldings() {
        long userId = USER_SEQ.incrementAndGet();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        healthService.submit(userId, new HealthRunRequest("SITE", null), null))
                .isInstanceOf(com.stockbuddy.core.common.BusinessException.class)
                .hasMessageContaining("暂无可体检的持仓");
    }

    private void stubQuote(String last) {
        when(aiEngineClient.batchQuotes(any())).thenReturn(Map.of("items", List.of(Map.of(
                "market", "A_SHARE", "secid", "1.601318", "currency", "CNY",
                "name", "中国平安", "last", last, "changePct", "1.00",
                "source", "TENCENT", "asOf", "2026-12-04T10:15:00+08:00", "stale", false)),
                "sourceHealth", "OK", "asOf", "2026-12-04T10:15:00+08:00"));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
