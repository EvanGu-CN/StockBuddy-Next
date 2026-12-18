package com.stockbuddy.core.alert.controller;

import com.stockbuddy.core.alert.domain.AlertSettingsRequest;
import com.stockbuddy.core.alert.domain.AlertSettingsView;
import com.stockbuddy.core.alert.domain.AlertView;
import com.stockbuddy.core.alert.service.AlertService;
import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.SseProgressBroker;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * Alert inbox + preferences (I-01). The SSE stream is per-user and keyed separately from
 * batch/job streams, so a client can keep both channels open.
 */
@RestController
@RequestMapping("/api/v2")
public class AlertController {

    private final AlertService alertService;
    private final SseProgressBroker sseProgressBroker;

    public AlertController(AlertService alertService, SseProgressBroker sseProgressBroker) {
        this.alertService = alertService;
        this.sseProgressBroker = sseProgressBroker;
    }

    @GetMapping("/alerts")
    public ApiResponse<List<AlertView>> list(
            @RequestParam(name = "unreadOnly", defaultValue = "false") boolean unreadOnly,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return ApiResponse.ok(alertService.list(UserContext.requireUserId(), unreadOnly, limit));
    }

    @GetMapping("/alerts/unread-count")
    public ApiResponse<Map<String, Integer>> unreadCount() {
        return ApiResponse.ok(Map.of("unreadCount", alertService.unreadCount(UserContext.requireUserId())));
    }

    @PostMapping("/alerts/{id}/read")
    public ApiResponse<Void> read(@PathVariable Long id) {
        alertService.markRead(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @PostMapping("/alerts/read-all")
    public ApiResponse<Map<String, Integer>> readAll() {
        int marked = alertService.markAllRead(UserContext.requireUserId());
        return ApiResponse.ok(Map.of("marked", marked));
    }

    @GetMapping(value = "/alerts/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(HttpServletResponse response) {
        Long userId = UserContext.requireUserId();
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        return sseProgressBroker.register("alerts:" + userId);
    }

    @GetMapping("/alert-settings")
    public ApiResponse<AlertSettingsView> settings() {
        return ApiResponse.ok(alertService.settings(UserContext.requireUserId()));
    }

    @PutMapping("/alert-settings")
    public ApiResponse<AlertSettingsView> updateSettings(@RequestBody AlertSettingsRequest request) {
        return ApiResponse.ok(alertService.updateSettings(UserContext.requireUserId(), request));
    }
}
