package com.stockbuddy.core.platform.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.domain.entity.AiBatch;
import com.stockbuddy.core.domain.entity.AiJob;
import com.stockbuddy.core.domain.mapper.AiBatchMapper;
import com.stockbuddy.core.domain.mapper.AiJobMapper;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.platform.domain.TaskCenterView;
import com.stockbuddy.core.platform.domain.TaskDetailView;
import com.stockbuddy.core.platform.domain.TaskPageView;
import com.stockbuddy.core.service.ValuationService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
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

    public TaskCenterService(ValuationService valuationService, JobOrchestrationService jobService,
                             AiBatchMapper batchMapper, AiJobMapper jobMapper) {
        this.valuationService = valuationService;
        this.jobService = jobService;
        this.batchMapper = batchMapper;
        this.jobMapper = jobMapper;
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
            batchMapper.selectList(batchQuery(userId, normalizedType, normalizedStatus)
                            .orderByDesc(AiBatch::getCreatedAt).orderByDesc(AiBatch::getBatchId)
                            .last("LIMIT " + scan))
                    .forEach(batch -> tasks.add(toTask(batch)));
        }
        if (jobMatches) {
            LambdaQueryWrapper<AiJob> query = jobQuery(userId, normalizedType, normalizedStatus);
            total += jobMapper.selectCount(query);
            jobMapper.selectList(jobQuery(userId, normalizedType, normalizedStatus)
                            .orderByDesc(AiJob::getCreatedAt).orderByDesc(AiJob::getJobId)
                            .last("LIMIT " + scan))
                    .forEach(job -> tasks.add(toTask(job)));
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
        int done = batch.successCount() + batch.failedCount();
        return new TaskCenterView(batch.batchId(), "BATCH", batch.batchType(), batch.status(),
                done, batch.totalCount(), batch.status(), batch.pointsCharged(),
                batch.createdAt(), batch.finishedAt());
    }

    private TaskCenterView toTask(JobView job) {
        return new TaskCenterView(job.jobId(), "JOB", job.jobType(), job.status(),
                job.progressCurrent(), job.progressTotal(), job.progressText(),
                job.pointsCharged(), job.createdAt(), job.finishedAt());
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

    private TaskCenterView toTask(AiBatch batch) {
        int done = (batch.getSuccessCount() == null ? 0 : batch.getSuccessCount())
                + (batch.getFailedCount() == null ? 0 : batch.getFailedCount());
        return new TaskCenterView(batch.getBatchId(), "BATCH", batch.getBatchType(), batch.getStatus(),
                done, batch.getTotalCount() == null ? 0 : batch.getTotalCount(), batch.getStatus(),
                batch.getPointsCharged() == null ? 0 : batch.getPointsCharged(),
                batch.getCreatedAt(), batch.getFinishedAt());
    }

    private TaskCenterView toTask(AiJob job) {
        return new TaskCenterView(job.getJobId(), "JOB", job.getJobType(), job.getStatus(),
                job.getProgressCurrent() == null ? 0 : job.getProgressCurrent(),
                job.getProgressTotal() == null ? 0 : job.getProgressTotal(),
                job.getProgressText(), job.getPointsCharged() == null ? 0 : job.getPointsCharged(),
                job.getCreatedAt(), job.getFinishedAt());
    }
}
