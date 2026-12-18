package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.BatchView;
import com.stockbuddy.core.controller.dto.ResearchRunDetail;
import com.stockbuddy.core.controller.dto.ResearchRunRequest;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.ResearchService;
import com.stockbuddy.core.service.SseProgressBroker;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/v2/research/runs")
public class ResearchController {

    private final ResearchService researchService;
    private final SseProgressBroker sseProgressBroker;

    public ResearchController(ResearchService researchService, SseProgressBroker sseProgressBroker) {
        this.researchService = researchService;
        this.sseProgressBroker = sseProgressBroker;
    }

    @PostMapping
    public ApiResponse<BatchView> create(@Valid @RequestBody ResearchRunRequest request) {
        return ApiResponse.ok(researchService.create(UserContext.requireUserId(), request));
    }

    @GetMapping
    public ApiResponse<List<BatchView>> list() {
        return ApiResponse.ok(researchService.listRuns(UserContext.requireUserId()));
    }

    @GetMapping("/{batchId}")
    public ApiResponse<ResearchRunDetail> detail(@PathVariable String batchId) {
        return ApiResponse.ok(researchService.getRun(UserContext.requireUserId(), batchId));
    }

    @PostMapping("/{batchId}/cancel")
    public ApiResponse<Void> cancel(@PathVariable String batchId) {
        researchService.cancel(UserContext.requireUserId(), batchId);
        return ApiResponse.ok();
    }

    @GetMapping(value = "/{batchId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String batchId, HttpServletResponse response) {
        Long userId = UserContext.requireUserId();
        researchService.assertRunOwner(userId, batchId);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        return sseProgressBroker.register(batchId);
    }
}
