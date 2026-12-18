package com.stockbuddy.core.platform.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.platform.domain.JobView;
import com.stockbuddy.core.platform.domain.TaskCenterView;
import com.stockbuddy.core.platform.domain.TaskDetailView;
import com.stockbuddy.core.platform.domain.TaskPageView;
import com.stockbuddy.core.platform.service.JobOrchestrationService;
import com.stockbuddy.core.platform.service.TaskCenterService;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.SseProgressBroker;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * Unified task center (H-05). Serves both {@code ai_batches} and {@code ai_jobs}; the old
 * {@code /api/v2/batches/{id}/stream} route is kept for backward compatibility.
 */
@RestController
@RequestMapping("/api/v2/tasks")
public class TaskCenterController {

    private final TaskCenterService taskCenterService;
    private final JobOrchestrationService jobService;
    private final SseProgressBroker sseProgressBroker;

    public TaskCenterController(TaskCenterService taskCenterService, JobOrchestrationService jobService,
                                SseProgressBroker sseProgressBroker) {
        this.taskCenterService = taskCenterService;
        this.jobService = jobService;
        this.sseProgressBroker = sseProgressBroker;
    }

    @GetMapping
    public ApiResponse<List<TaskCenterView>> list(
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return ApiResponse.ok(taskCenterService.list(UserContext.requireUserId(), limit));
    }

    /**
     * M-06 filtered + paged list for the task center workbench. Kept next to the legacy
     * aggregate list so the response shape of {@code GET /api/v2/tasks} does not change.
     */
    @GetMapping("/page")
    public ApiResponse<TaskPageView> page(
            @RequestParam(name = "type", required = false) String type,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.ok(taskCenterService.page(UserContext.requireUserId(), type, status, offset, limit));
    }

    @GetMapping("/{id}")
    public ApiResponse<TaskDetailView> detail(@PathVariable String id) {
        return ApiResponse.ok(taskCenterService.detail(UserContext.requireUserId(), id));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<Void> cancel(@PathVariable String id) {
        taskCenterService.cancel(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String id, HttpServletResponse response) {
        Long userId = UserContext.requireUserId();
        taskCenterService.assertOwned(userId, id);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        return sseProgressBroker.register(id);
    }

    /** Job-only detail alias used by the holding-health drawer. */
    @GetMapping("/jobs/{id}")
    public ApiResponse<JobView> job(@PathVariable String id) {
        return ApiResponse.ok(jobService.getJob(UserContext.requireUserId(), id));
    }
}
