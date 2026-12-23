package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.FeedbackSummaryView;
import com.stockbuddy.core.controller.dto.FeedbackView;
import com.stockbuddy.core.controller.dto.SubmitFeedbackRequest;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.FeedbackService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Online feedback endpoints powering the badcase-to-eval regression loop.
 */
@RestController
@RequestMapping("/api/v2/feedback")
public class FeedbackController {

    private final FeedbackService feedbackService;

    public FeedbackController(FeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    @PostMapping
    public ApiResponse<FeedbackView> submit(@RequestBody SubmitFeedbackRequest request) {
        return ApiResponse.ok(feedbackService.submit(UserContext.requireUserId(), request));
    }

    @GetMapping
    public ApiResponse<FeedbackSummaryView> list(
            @RequestParam(required = false) String rating,
            @RequestParam(required = false) String targetType) {
        return ApiResponse.ok(feedbackService.list(UserContext.requireUserId(), rating, targetType));
    }

    @GetMapping("/mine")
    public ApiResponse<Map<String, FeedbackView>> mine(
            @RequestParam String targetType,
            @RequestParam(required = false) String targetIds) {
        List<String> ids = (targetIds == null || targetIds.isBlank())
                ? List.of()
                : Arrays.stream(targetIds.split(",")).toList();
        return ApiResponse.ok(feedbackService.lookupMine(UserContext.requireUserId(), targetType, ids));
    }

    @PostMapping("/{id:\\d+}/promote-eval")
    public ApiResponse<FeedbackView> promoteToEval(@PathVariable Long id) {
        return ApiResponse.ok(feedbackService.promoteToEval(UserContext.requireUserId(), id));
    }

    @GetMapping("/eval-export")
    public ApiResponse<Map<String, Object>> exportEval() {
        return ApiResponse.ok(feedbackService.exportBadcaseEval(UserContext.requireUserId()));
    }
}
