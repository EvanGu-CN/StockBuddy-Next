package com.stockbuddy.core.platform.service;

import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.entity.HoldingHealthReport;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import com.stockbuddy.core.domain.mapper.HoldingHealthReportMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import com.stockbuddy.core.service.AiMetricsService;
import com.stockbuddy.core.service.HtmlSanitizerService;
import com.stockbuddy.core.service.PointLedgerService;
import com.stockbuddy.core.service.SseProgressBroker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Terminal transition of an {@code ai_jobs} row: status CAS, optional health-report
 * persistence, idempotent refund, slot release and SSE completion.
 *
 * <p>The job row is locked with {@code SELECT ... FOR UPDATE}, so duplicate Kafka events,
 * a concurrent cancel and the heartbeat reconciler cannot double-insert a report or double
 * refund. Redis side effects run only after the database transaction commits.
 */
@Service
public class JobFinalizeService {

    private static final Logger log = LoggerFactory.getLogger(JobFinalizeService.class);
    private static final Set<String> TERMINAL =
            Set.of("CANCELLED", "DONE", "PARTIAL", "ERROR");

    private final AiJobMapper jobMapper;
    private final HoldingHealthReportMapper healthReportMapper;
    private final PointLedgerService pointLedgerService;
    private final ConcurrencySlotManager slotManager;
    private final HtmlSanitizerService sanitizer;
    private final SseProgressBroker sseProgressBroker;
    private final AiMetricsService metricsService;

    public JobFinalizeService(AiJobMapper jobMapper, HoldingHealthReportMapper healthReportMapper,
                              PointLedgerService pointLedgerService, ConcurrencySlotManager slotManager,
                              HtmlSanitizerService sanitizer, SseProgressBroker sseProgressBroker,
                              AiMetricsService metricsService) {
        this.jobMapper = jobMapper;
        this.healthReportMapper = healthReportMapper;
        this.pointLedgerService = pointLedgerService;
        this.slotManager = slotManager;
        this.sanitizer = sanitizer;
        this.sseProgressBroker = sseProgressBroker;
        this.metricsService = metricsService;
    }

    @Transactional
    public boolean finalizeJob(String jobId, String status, int current, int total, String progressText,
                               String errorCode, String errorMessage, String reportMarkdown,
                               String snapshotJson, String modelName, String promptVersion) {
        if (!TERMINAL.contains(status)) {
            throw new IllegalArgumentException("not a terminal job status: " + status);
        }
        AiJob job = jobMapper.selectForUpdate(jobId);
        if (job == null || TERMINAL.contains(job.getStatus())) {
            return false;
        }
        if (reportMarkdown != null && !reportMarkdown.isBlank()
                && "HOLDING_HEALTH".equals(job.getJobType())) {
            HoldingHealthReport report = new HoldingHealthReport();
            report.setUserId(job.getUserId());
            report.setJobId(jobId);
            report.setPromptVersion(promptVersion == null ? "holding-health-v1" : promptVersion);
            report.setModelName(modelName);
            report.setSnapshotJson(snapshotJson);
            report.setReportMarkdown(reportMarkdown);
            report.setSanitizedHtml(sanitizer.sanitize(reportMarkdown));
            healthReportMapper.insert(report);
            jobMapper.updateResult(jobId, "HOLDING_HEALTH_REPORT", String.valueOf(report.getId()));
        }

        int updated = jobMapper.markTerminal(jobId, status, current, total, progressText,
                errorCode, errorMessage);
        if (updated == 0) {
            return false;
        }
        metricsService.outcome("job", status);
        boolean refunded = false;
        int points = job.getPointsCharged() == null ? 0 : job.getPointsCharged();
        if (("ERROR".equals(status) || "CANCELLED".equals(status)) && points > 0) {
            String feature = PointLedgerService.jobFeatureLabel(job.getJobType());
            PointLedgerService.LedgerContext refundContext = new PointLedgerService.LedgerContext(
                    feature, null, null, null, null, jobId, feature);
            refunded = pointLedgerService.refundJobIdempotently(job.getUserId(), jobId, points,
                    "JOB_REFUND:" + jobId, null, refundContext);
            if (refunded) {
                metricsService.refund("job", points);
            }
            jobMapper.clearPointsCharged(jobId);
        }
        boolean didRefund = refunded;
        afterCommit(() -> {
            slotManager.release(job.getUserId());
            publishStatus(jobId, status, errorCode);
            sseProgressBroker.complete(jobId);
            log.info("job {} finalized status={} refunded={}", jobId, status, didRefund);
        });
        return true;
    }

    /**
     * Cancel path for a QUEUED job: nothing has been dispatched yet, so it can go terminal
     * immediately and the user gets the points back without waiting for a worker.
     */
    @Transactional
    public boolean cancelQueued(String jobId) {
        return finalizeJob(jobId, "CANCELLED", 0, 0, "已取消", "JOB_CANCELLED",
                "用户取消任务", null, null, null, null);
    }

    public void publishStatus(String jobId, String status, String errorCode) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", jobId);
        payload.put("status", status);
        if (errorCode != null) {
            payload.put("errorCode", errorCode);
        }
        sseProgressBroker.publish(jobId, "job-status", payload);
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
