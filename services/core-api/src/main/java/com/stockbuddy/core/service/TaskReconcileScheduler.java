package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reconciliation sweep: refunds stale dispatched/running tasks and honours cancellation
 * markers so that no user is charged for work that never completes.
 */
@Component
public class TaskReconcileScheduler {

    private static final Logger log = LoggerFactory.getLogger(TaskReconcileScheduler.class);

    private final AiTaskItemMapper taskItemMapper;
    private final PointLedgerService pointLedgerService;
    private final BatchProgressService batchProgressService;
    private final SseProgressBroker sseProgressBroker;
    private final StringRedisTemplate redisTemplate;

    @Value("${stockbuddy.reconcile.stale-minutes:15}")
    private long staleMinutes;

    public TaskReconcileScheduler(AiTaskItemMapper taskItemMapper, PointLedgerService pointLedgerService,
                                  BatchProgressService batchProgressService, SseProgressBroker sseProgressBroker,
                                  StringRedisTemplate redisTemplate) {
        this.taskItemMapper = taskItemMapper;
        this.pointLedgerService = pointLedgerService;
        this.batchProgressService = batchProgressService;
        this.sseProgressBroker = sseProgressBroker;
        this.redisTemplate = redisTemplate;
    }

    @Scheduled(initialDelayString = "${stockbuddy.reconcile.initial-delay-ms:10000}",
            fixedDelayString = "${stockbuddy.reconcile.poll-interval-ms:60000}")
    public void scheduledReconcile() {
        try {
            reconcileOnce();
        } catch (Exception ex) {
            log.warn("reconcile cycle failed: {}", ex.getMessage());
        }
    }

    @Transactional
    public int reconcileOnce() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(Math.max(1, staleMinutes));
        int changed = 0;
        Set<String> affectedBatches = new LinkedHashSet<>();

        List<AiTaskItem> stale = taskItemMapper.selectList(new LambdaQueryWrapper<AiTaskItem>()
                .in(AiTaskItem::getStatus, List.of("DISPATCHED", "RUNNING"))
                .isNotNull(AiTaskItem::getDispatchedAt)
                .lt(AiTaskItem::getDispatchedAt, cutoff));
        for (AiTaskItem item : stale) {
            markTerminal(item, "FAILED", "TASK_TIMEOUT", "任务超时未回传，自动退款");
            refund(item);
            affectedBatches.add(item.getBatchId());
            changed++;
        }

        List<AiTaskItem> active = taskItemMapper.selectList(new LambdaQueryWrapper<AiTaskItem>()
                .in(AiTaskItem::getStatus, List.of("PENDING", "DISPATCHED", "RUNNING")));
        for (AiTaskItem item : active) {
            if (Boolean.TRUE.equals(redisTemplate.hasKey("sb2:cancel:" + item.getBatchId()))) {
                markTerminal(item, "CANCELLED", "TASK_CANCELLED", "用户取消批次，自动退款");
                refund(item);
                affectedBatches.add(item.getBatchId());
                changed++;
            }
        }

        for (String batchId : affectedBatches) {
            batchProgressService.finalizeBatch(batchId);
        }
        return changed;
    }

    private void markTerminal(AiTaskItem item, String status, String errorCode, String errorMessage) {
        item.setStatus(status);
        item.setFinishedAt(LocalDateTime.now());
        item.setErrorCode(errorCode);
        item.setErrorMessage(errorMessage);
        taskItemMapper.updateById(item);
        sseProgressBroker.publish(item.getBatchId(), "task-progress",
                Map.of("subTaskId", item.getSubTaskId(), "status", status, "errorCode", errorCode));
    }

    private void refund(AiTaskItem item) {
        if (item.getUnitPoints() != null && item.getUnitPoints() > 0) {
            PointLedgerService.LedgerContext context = new PointLedgerService.LedgerContext(
                    "AI 任务", item.getStockName(), item.getMarket(), item.getSecid(),
                    null, item.getBatchId(), "任务失败或取消退款");
            pointLedgerService.refundItemIdempotently(item.getUserId(), item.getId(),
                    item.getUnitPoints(), "refund:item:" + item.getId(), null, context);
        }
    }
}
