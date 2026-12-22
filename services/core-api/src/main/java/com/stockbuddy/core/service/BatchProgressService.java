package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.governance.ConcurrencySlotManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Recomputes batch counters after every terminal item transition and releases the
 * per-user concurrency slot once the batch is finished.
 */
@Service
public class BatchProgressService {

    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "PARTIAL_DEGRADED", "FAILED", "CANCELLED");
    private static final Set<String> SUCCESS = Set.of("SUCCEEDED", "PARTIAL_DEGRADED");
    private static final Set<String> FAILED = Set.of("FAILED", "CANCELLED");

    private final AiBatchMapper batchMapper;
    private final AiTaskItemMapper taskItemMapper;
    private final ConcurrencySlotManager slotManager;
    private final SseProgressBroker sseProgressBroker;
    private final StringRedisTemplate redisTemplate;

    public BatchProgressService(AiBatchMapper batchMapper, AiTaskItemMapper taskItemMapper,
                                ConcurrencySlotManager slotManager, SseProgressBroker sseProgressBroker,
                                StringRedisTemplate redisTemplate) {
        this.batchMapper = batchMapper;
        this.taskItemMapper = taskItemMapper;
        this.slotManager = slotManager;
        this.sseProgressBroker = sseProgressBroker;
        this.redisTemplate = redisTemplate;
    }

    @Transactional
    public void finalizeBatch(String batchId) {
        AiBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            return;
        }
        List<AiTaskItem> items = taskItemMapper.selectList(
                new LambdaQueryWrapper<AiTaskItem>().eq(AiTaskItem::getBatchId, batchId));
        int success = 0;
        int failed = 0;
        int pending = 0;
        for (AiTaskItem item : items) {
            if (SUCCESS.contains(item.getStatus())) {
                success++;
            } else if (FAILED.contains(item.getStatus())) {
                failed++;
            } else if (!TERMINAL.contains(item.getStatus())) {
                pending++;
            }
        }
        boolean cancelRequested = Boolean.TRUE.equals(redisTemplate.hasKey("sb2:cancel:" + batchId));
        batch.setSuccessCount(success);
        batch.setFailedCount(failed);

        if (pending == 0) {
            String terminalStatus;
            if (cancelRequested) {
                terminalStatus = "CANCELLED";
            } else if (success == 0 && failed > 0) {
                terminalStatus = "ERROR";
            } else {
                terminalStatus = "DONE";
            }
            batch.setStatus(terminalStatus);
            batch.setFinishedAt(LocalDateTime.now());
            batchMapper.updateById(batch);
            slotManager.release(batch.getUserId());
            publishStatus(batchId, batch.getStatus());
            sseProgressBroker.complete(batchId);
        } else {
            batch.setStatus(cancelRequested ? "CANCELLING" : "RUNNING");
            batchMapper.updateById(batch);
            publishStatus(batchId, batch.getStatus());
        }
    }

    public void publishStatus(String batchId, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("batchId", batchId);
        payload.put("status", status);
        sseProgressBroker.publish(batchId, "batch-status", payload);
    }
}
