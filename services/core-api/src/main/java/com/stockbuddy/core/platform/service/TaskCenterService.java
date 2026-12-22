package com.stockbuddy.core.platform.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.TaskItemView;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import com.stockbuddy.core.domain.mapper.AiTaskItemMapper;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.platform.domain.TaskCenterView;
import com.stockbuddy.core.platform.domain.TaskDetailView;
import com.stockbuddy.core.platform.domain.TaskPageView;
import com.stockbuddy.core.service.PointLedgerService;
import com.stockbuddy.core.service.ValuationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Unified task center (H-05): merges the fan-out {@code ai_batches} model and the
 * single-instance {@code ai_jobs} model behind one id-based API, without touching either
 * table's lifecycle. Existing {@code /api/v2/batches/**} routes stay untouched.
 */
@Service
public class TaskCenterService {

    /** Non-terminal states of each model, used by the {@code status=ACTIVE} group filter. */
    private static final Set<String> BATCH_ACTIVE_STATUSES = Set.of("RUNNING", "CANCELLING");
    private static final Set<String> JOB_ACTIVE_STATUSES = Set.of("QUEUED", "RUNNING", "CANCELLING");
    /** Column domains (see the ENUM definitions in V2 / V11); a filter outside them skips the source. */
    private static final Set<String> BATCH_TYPES = Set.of("VALUATION", "RESEARCH");
    private static final Set<String> BATCH_STATUSES =
            Set.of("RUNNING", "CANCELLING", "CANCELLED", "DONE", "ERROR");
    private static final Set<String> JOB_TYPES = Set.of("OVERVIEW_DIGEST", "HOLDING_HEALTH",
            "DISCOVERY_SCOPE", "DISCOVERY_RUN", "RESEARCH_RUN");
    private static final Set<String> JOB_STATUSES =
            Set.of("QUEUED", "RUNNING", "CANCELLING", "CANCELLED", "DONE", "PARTIAL", "ERROR");
    private static final int MAX_PAGE_SIZE = 100;
    /** Merged paging is done in memory, so the scan window per source is bounded on purpose. */
    private static final int MAX_SCAN = 200;

    private final ValuationService valuationService;
    private final JobOrchestrationService jobService;
    private final AiBatchMapper batchMapper;
    private final AiJobMapper jobMapper;
    @Nullable
    private final AiTaskItemMapper taskItemMapper;
    @Nullable
    private final PointLedgerService pointLedgerService;

    public TaskCenterService(ValuationService valuationService, JobOrchestrationService jobService,
                             AiBatchMapper batchMapper, AiJobMapper jobMapper) {
        this(valuationService, jobService, batchMapper, jobMapper, null, null);
    }

    @Autowired
    public TaskCenterService(ValuationService valuationService, JobOrchestrationService jobService,
                             AiBatchMapper batchMapper, AiJobMapper jobMapper,
                             @Nullable AiTaskItemMapper taskItemMapper,
                             @Nullable PointLedgerService pointLedgerService) {
        this.valuationService = valuationService;
        this.jobService = jobService;
        this.batchMapper = batchMapper;
        this.jobMapper = jobMapper;
        this.taskItemMapper = taskItemMapper;
        this.pointLedgerService = pointLedgerService;
    }

    public List<TaskCenterView> list(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        List<TaskCenterView> tasks = new ArrayList<>();
        for (BatchView batch : valuationService.listBatches(userId)) {
            tasks.add(toTask(batch));
        }
        for (JobView job : jobService.listJobs(userId, safeLimit)) {
            tasks.add(toTask(job));
        }
        tasks.sort(Comparator.comparing(TaskCenterView::createdAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(TaskCenterView::id, Comparator.reverseOrder()));
        return tasks.size() > safeLimit ? List.copyOf(tasks.subList(0, safeLimit)) : List.copyOf(tasks);
    }

    /**
     * M-06 filtered + paged unified list. {@code total} is exact (two count queries), while the
     * page itself is merged in memory over the newest {@link #MAX_SCAN} rows of each source, so
     * {@code offset} is clamped to keep the window inside that bound.
     */
    public TaskPageView page(Long userId, String type, String status, int offset, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        int safeOffset = Math.max(0, Math.min(offset, MAX_SCAN - safeLimit));
        String normalizedType = normalize(type);
        String normalizedStatus = normalize(status);

        // A filter value outside a source's own domain can never match there, and pushing it into
        // the SQL would trip the ENUM column on H2 — so that source is simply skipped.
        boolean batchMatches = accepts(BATCH_TYPES, normalizedType)
                && accepts(BATCH_STATUSES, normalizedStatus);
        boolean jobMatches = accepts(JOB_TYPES, normalizedType) && accepts(JOB_STATUSES, normalizedStatus);

        long total = 0;
        int scan = safeOffset + safeLimit;
        List<TaskCenterView> tasks = new ArrayList<>();
        if (batchMatches) {
            LambdaQueryWrapper<AiBatch> query = batchQuery(userId, normalizedType, normalizedStatus);
            total += batchMapper.selectCount(query);
            List<AiBatch> batches = batchMapper.selectList(batchQuery(userId, normalizedType, normalizedStatus)
                    .orderByDesc(AiBatch::getCreatedAt).orderByDesc(AiBatch::getBatchId)
                    .last("LIMIT " + scan));
            Map<String, List<AiTaskItem>> itemsByBatch = loadItemsByBatch(userId, batches);
            batches.forEach(batch -> tasks.add(toTask(batch, itemsByBatch.getOrDefault(batch.getBatchId(), List.of()))));
        }
        if (jobMatches) {
            LambdaQueryWrapper<AiJob> query = jobQuery(userId, normalizedType, normalizedStatus);
            total += jobMapper.selectCount(query);
            jobMapper.selectList(jobQuery(userId, normalizedType, normalizedStatus)
                            .orderByDesc(AiJob::getCreatedAt).orderByDesc(AiJob::getJobId)
                            .last("LIMIT " + scan))
                    .forEach(job -> tasks.add(toTask(userId, job)));
        }
        tasks.sort(Comparator.comparing(TaskCenterView::createdAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(TaskCenterView::id, Comparator.reverseOrder()));
        List<TaskCenterView> items = tasks.size() <= safeOffset
                ? List.of()
                : List.copyOf(tasks.subList(safeOffset, Math.min(tasks.size(), safeOffset + safeLimit)));
        return new TaskPageView(items, total, safeOffset, safeLimit);
    }

    public TaskDetailView detail(Long userId, String id) {
        AiBatch batch = ownedBatch(userId, id);
        if (batch != null) {
            BatchView view = valuationService.getBatch(userId, id);
            return new TaskDetailView(toTask(view), null, view);
        }
        JobView job = jobService.getJob(userId, id);
        return new TaskDetailView(toTask(job), job, null);
    }

    public void cancel(Long userId, String id) {
        AiBatch batch = ownedBatch(userId, id);
        if (batch != null) {
            valuationService.cancel(userId, id);
            return;
        }
        jobService.cancel(userId, id);
    }

    public void assertOwned(Long userId, String id) {
        if (ownedBatch(userId, id) != null) {
            return;
        }
        jobService.assertOwned(userId, id);
    }

    private AiBatch ownedBatch(Long userId, String id) {
        AiBatch batch = batchMapper.selectById(id);
        if (batch == null) {
            return null;
        }
        if (!userId.equals(batch.getUserId())) {
            // do not leak another user's batch: fall through only when it is not ours
            return null;
        }
        return batch;
    }

    private TaskCenterView toTask(BatchView batch) {
        int success = batch.successCount();
        int failed = batch.failedCount();
        int done = success + failed;
        String displayStatus = deriveBatchDisplayStatus(batch.status(), success, failed);
        List<TaskItemView> items = batch.items() == null ? List.of() : batch.items();
        String firstName = items.isEmpty() ? null : items.get(0).stockName();
        String firstCode = items.isEmpty() ? null : shortCode(items.get(0).secid());
        String typeLabel = "VALUATION".equalsIgnoreCase(batch.batchType()) ? "AI 估值" : "深度研报";
        String targetSummary = buildTargetSummary(firstName, firstCode, items.size());
        String title = targetSummary == null ? typeLabel : targetSummary + " · " + typeLabel;
        boolean byok = "BYOK".equalsIgnoreCase(batch.aiSource());
        int refundedPoints = byok ? 0 : items.stream()
                .filter(TaskItemView::refunded)
                .mapToInt(item -> Math.max(0, item.unitPoints()))
                .sum();
        int netPoints = byok ? 0 : Math.max(0, batch.pointsCharged() - refundedPoints);
        String resultType = null;
        String resultId = null;
        for (TaskItemView item : items) {
            if (item.resultId() != null) {
                resultId = String.valueOf(item.resultId());
                resultType = "VALUATION".equalsIgnoreCase(batch.batchType()) ? "VALUATION" : "RESEARCH_REPORT";
                break;
            }
        }
        return new TaskCenterView(batch.batchId(), "BATCH", batch.batchType(), displayStatus,
                done, batch.totalCount(), batchProgressText(displayStatus, success, failed),
                batch.pointsCharged(), batch.createdAt(), batch.finishedAt(),
                title, targetSummary, success, failed, refundedPoints, netPoints,
                batch.aiSource(), resultType, resultId, null);
    }

    private TaskCenterView toTask(JobView job) {
        String title = jobTypeLabel(job.jobType());
        boolean byok = "BYOK".equalsIgnoreCase(job.aiSource());
        boolean refunded = !byok && job.refunded();
        int refundedPoints = refunded ? Math.max(1, job.pointsCharged()) : 0;
        int netPoints = byok ? 0 : Math.max(0, job.pointsCharged() - refundedPoints);
        return new TaskCenterView(job.jobId(), "JOB", job.jobType(), job.status(),
                job.progressCurrent(), job.progressTotal(), job.progressText(),
                job.pointsCharged(), job.createdAt(), job.finishedAt(),
                title, title, "DONE".equalsIgnoreCase(job.status()) ? 1 : 0,
                "ERROR".equalsIgnoreCase(job.status()) ? 1 : 0,
                refundedPoints, netPoints, job.aiSource(), job.resultType(), job.resultId(), null);
    }

    private LambdaQueryWrapper<AiBatch> batchQuery(Long userId, String type, String status) {
        LambdaQueryWrapper<AiBatch> query = new LambdaQueryWrapper<AiBatch>()
                .eq(AiBatch::getUserId, userId);
        if (type != null) {
            query.eq(AiBatch::getBatchType, type);
        }
        applyStatus(query, AiBatch::getStatus, status, BATCH_ACTIVE_STATUSES);
        return query;
    }

    private LambdaQueryWrapper<AiJob> jobQuery(Long userId, String type, String status) {
        LambdaQueryWrapper<AiJob> query = new LambdaQueryWrapper<AiJob>()
                .eq(AiJob::getUserId, userId);
        if (type != null) {
            query.eq(AiJob::getJobType, type);
        }
        applyStatus(query, AiJob::getStatus, status, JOB_ACTIVE_STATUSES);
        return query;
    }

    private <T> void applyStatus(LambdaQueryWrapper<T> query,
                                 com.baomidou.mybatisplus.core.toolkit.support.SFunction<T, String> column,
                                 String status, Set<String> activeStatuses) {
        if (status == null) {
            return;
        }
        if ("ACTIVE".equals(status)) {
            query.in(column, activeStatuses);
        } else {
            query.eq(column, status);
        }
    }

    /** Null means "no filter"; {@code ACTIVE} is a group resolved per source. */
    private boolean accepts(Set<String> domain, String filter) {
        return filter == null || "ACTIVE".equals(filter) || domain.contains(filter);
    }

    /** Blank means "no filter"; everything else is upper-cased so the API is case-insensitive. */
    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private Map<String, List<AiTaskItem>> loadItemsByBatch(Long userId, List<AiBatch> batches) {
        if (taskItemMapper == null || batches == null || batches.isEmpty()) {
            return Map.of();
        }
        List<String> batchIds = batches.stream().map(AiBatch::getBatchId).toList();
        List<AiTaskItem> rows = taskItemMapper.selectList(new LambdaQueryWrapper<AiTaskItem>()
                .eq(AiTaskItem::getUserId, userId)
                .in(AiTaskItem::getBatchId, batchIds)
                .orderByAsc(AiTaskItem::getId));
        Map<String, List<AiTaskItem>> map = new HashMap<>();
        for (AiTaskItem row : rows) {
            map.computeIfAbsent(row.getBatchId(), k -> new ArrayList<>()).add(row);
        }
        return map;
    }

    private TaskCenterView toTask(AiBatch batch, List<AiTaskItem> items) {
        int success = batch.getSuccessCount() == null ? 0 : batch.getSuccessCount();
        int failed = batch.getFailedCount() == null ? 0 : batch.getFailedCount();
        int done = success + failed;
        int charged = batch.getPointsCharged() == null ? 0 : batch.getPointsCharged();
        String displayStatus = deriveBatchDisplayStatus(batch.getStatus(), success, failed);
        String firstName = items.isEmpty() ? null : items.get(0).getStockName();
        String firstCode = items.isEmpty() ? null : shortCode(items.get(0).getSecid());
        String typeLabel = "VALUATION".equalsIgnoreCase(batch.getBatchType()) ? "AI 估值" : "深度研报";
        String targetSummary = buildTargetSummary(firstName, firstCode, items.size());
        String title = targetSummary == null ? typeLabel : targetSummary + " · " + typeLabel;
        boolean byok = "BYOK".equalsIgnoreCase(batch.getAiSource());
        int refundedPoints = byok ? 0 : items.stream()
                .filter(item -> item.getRefunded() != null && item.getRefunded() == 1)
                .mapToInt(item -> item.getUnitPoints() == null ? 0 : Math.max(0, item.getUnitPoints()))
                .sum();
        int netPoints = byok ? 0 : Math.max(0, charged - refundedPoints);
        String resultType = null;
        String resultId = null;
        for (AiTaskItem item : items) {
            if (item.getResultId() != null) {
                resultId = String.valueOf(item.getResultId());
                resultType = "VALUATION".equalsIgnoreCase(batch.getBatchType()) ? "VALUATION" : "RESEARCH_REPORT";
                break;
            }
        }
        return new TaskCenterView(batch.getBatchId(), "BATCH", batch.getBatchType(), displayStatus,
                done, batch.getTotalCount() == null ? 0 : batch.getTotalCount(),
                batchProgressText(displayStatus, success, failed),
                charged, batch.getCreatedAt(), batch.getFinishedAt(),
                title, targetSummary, success, failed, refundedPoints, netPoints,
                batch.getAiSource(), resultType, resultId, null);
    }

    private TaskCenterView toTask(Long userId, AiJob job) {
        String title = jobTypeLabel(job.getJobType());
        boolean byok = "BYOK".equalsIgnoreCase(job.getAiSource());
        boolean refunded = !byok && pointLedgerService != null
                && pointLedgerService.isJobRefunded(userId, job.getJobId());
        int charged = job.getPointsCharged() == null ? 0 : job.getPointsCharged();
        int refundedPoints = (!byok && refunded) ? Math.max(1, charged) : 0;
        int netPoints = byok ? 0 : Math.max(0, charged - refundedPoints);
        return new TaskCenterView(job.getJobId(), "JOB", job.getJobType(), job.getStatus(),
                job.getProgressCurrent() == null ? 0 : job.getProgressCurrent(),
                job.getProgressTotal() == null ? 0 : job.getProgressTotal(),
                job.getProgressText(), charged, job.getCreatedAt(), job.getFinishedAt(),
                title, title, "DONE".equalsIgnoreCase(job.getStatus()) ? 1 : 0,
                "ERROR".equalsIgnoreCase(job.getStatus()) ? 1 : 0,
                refundedPoints, netPoints, job.getAiSource(),
                job.getResultType(), job.getResultId(), null);
    }

    private static String deriveBatchDisplayStatus(String rawStatus, int success, int failed) {
        if ("DONE".equalsIgnoreCase(rawStatus) && success == 0 && failed > 0) {
            return "ERROR";
        }
        return rawStatus;
    }

    private static String batchProgressText(String status, int success, int failed) {
        if ("CANCELLED".equalsIgnoreCase(status)) {
            return "已取消";
        }
        if ("ERROR".equalsIgnoreCase(status)) {
            return failed > 0 ? "失败 " + failed + " 项" : "失败";
        }
        if ("DONE".equalsIgnoreCase(status) && failed > 0) {
            return "成功 " + success + " / 失败 " + failed;
        }
        if ("DONE".equalsIgnoreCase(status)) {
            return "已完成";
        }
        return "处理中";
    }

    private static String buildTargetSummary(String firstName, String firstCode, int count) {
        if (firstName == null || firstName.isBlank()) {
            return null;
        }
        String label = (firstCode == null || firstCode.isBlank()) ? firstName : firstName + " (" + firstCode + ")";
        return count <= 1 ? label : label + " 等 " + count + " 只";
    }

    private static String shortCode(String secid) {
        if (secid == null || secid.isBlank()) {
            return null;
        }
        int dot = secid.indexOf('.');
        return dot >= 0 && dot + 1 < secid.length() ? secid.substring(dot + 1) : secid;
    }

    private static String jobTypeLabel(String jobType) {
        if (jobType == null) {
            return "专项任务";
        }
        return switch (jobType.toUpperCase(Locale.ROOT)) {
            case "HOLDING_HEALTH" -> "持仓体检";
            case "OVERVIEW_DIGEST" -> "资讯解读";
            case "DISCOVERY_SCOPE" -> "主题范围梳理";
            case "DISCOVERY_RUN" -> "主题选股";
            case "RESEARCH_RUN" -> "深度研报";
            default -> "专项任务";
        };
    }
}
