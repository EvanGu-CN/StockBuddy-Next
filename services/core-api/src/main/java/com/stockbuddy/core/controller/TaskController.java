package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.SseProgressBroker;
import com.stockbuddy.core.service.ValuationService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v2/batches")
public class TaskController {

    private static final Set<String> TERMINAL_STATUSES = Set.of("DONE", "ERROR", "CANCELLED");

    private final ValuationService valuationService;
    private final SseProgressBroker sseProgressBroker;

    public TaskController(ValuationService valuationService, SseProgressBroker sseProgressBroker) {
        this.valuationService = valuationService;
        this.sseProgressBroker = sseProgressBroker;
    }

    @GetMapping
    public ApiResponse<List<BatchView>> list() {
        return ApiResponse.ok(valuationService.listBatches(UserContext.requireUserId()));
    }

    @GetMapping("/{id}")
    public ApiResponse<BatchView> detail(@PathVariable String id) {
        return ApiResponse.ok(valuationService.getBatch(UserContext.requireUserId(), id));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<Void> cancel(@PathVariable String id) {
        valuationService.cancel(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String id, HttpServletResponse response) {
        Long userId = UserContext.requireUserId();
        BatchView batch = valuationService.getBatch(userId, id);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("batchId", id);
        snapshot.put("status", batch.status());
        if (batch.status() != null && TERMINAL_STATUSES.contains(batch.status())) {
            SseEmitter emitter = new SseEmitter(5_000L);
            try {
                emitter.send(SseEmitter.event().name("batch-status")
                        .data(snapshot, MediaType.APPLICATION_JSON));
            } catch (IOException ignored) {
                // client disconnected early
            }
            emitter.complete();
            return emitter;
        }
        return sseProgressBroker.register(id, snapshot);
    }
}
