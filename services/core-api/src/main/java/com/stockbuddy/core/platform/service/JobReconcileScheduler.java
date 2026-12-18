package com.stockbuddy.core.platform.service;

import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Zombie-job reconciliation (H-05, design 4.4): a RUNNING job whose heartbeat is older than
 * 90 seconds is terminally failed and refunded; a CANCELLING job that never acknowledges is
 * completed as CANCELLED. Refunds are idempotent through {@code JOB_REFUND:{jobId}}.
 */
@Component
public class JobReconcileScheduler {

    private static final Logger log = LoggerFactory.getLogger(JobReconcileScheduler.class);

    private final AiJobMapper jobMapper;
    private final JobFinalizeService finalizeService;

    @Value("${stockbuddy.jobs.heartbeat-timeout-seconds:90}")
    private long heartbeatTimeoutSeconds;

    public JobReconcileScheduler(AiJobMapper jobMapper, JobFinalizeService finalizeService) {
        this.jobMapper = jobMapper;
        this.finalizeService = finalizeService;
    }

    @Scheduled(initialDelayString = "${stockbuddy.jobs.reconcile-initial-delay-ms:15000}",
            fixedDelayString = "${stockbuddy.jobs.reconcile-interval-ms:60000}")
    public void scheduledReconcile() {
        try {
            reconcileOnce();
        } catch (Exception ex) {
            log.warn("job reconcile cycle failed: {}", ex.getMessage());
        }
    }

    public int reconcileOnce() {
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(Math.max(1, heartbeatTimeoutSeconds));
        int changed = 0;
        List<AiJob> stale = jobMapper.selectStaleRunning(cutoff);
        for (AiJob job : stale) {
            boolean finalized = finalizeService.finalizeJob(job.getJobId(), "ERROR",
                    value(job.getProgressCurrent()), value(job.getProgressTotal()),
                    "任务心跳超时", "JOB_HEARTBEAT_TIMEOUT",
                    "任务超过 " + heartbeatTimeoutSeconds + " 秒未回传心跳，已自动终止并退款",
                    null, null, null, null);
            if (finalized) {
                changed++;
            }
        }
        List<AiJob> staleCancelling = jobMapper.selectStaleCancelling(cutoff);
        for (AiJob job : staleCancelling) {
            boolean finalized = finalizeService.finalizeJob(job.getJobId(), "CANCELLED",
                    value(job.getProgressCurrent()), value(job.getProgressTotal()),
                    "已取消", "JOB_CANCELLED", "取消后工作进程未回传，已按取消结算",
                    null, null, null, null);
            if (finalized) {
                changed++;
            }
        }
        if (changed > 0) {
            log.info("job reconcile finalized {} stale jobs", changed);
        }
        return changed;
    }

    private int value(Integer raw) {
        return raw == null ? 0 : raw;
    }
}
