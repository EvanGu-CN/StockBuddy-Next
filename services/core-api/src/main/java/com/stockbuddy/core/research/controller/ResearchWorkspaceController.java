package com.stockbuddy.core.research.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.research.domain.DiscoveryView;
import com.stockbuddy.core.research.domain.ResearchReportDetail;
import com.stockbuddy.core.research.domain.SaveDiscoveryRequest;
import com.stockbuddy.core.research.domain.SaveNewsDigestRequest;
import com.stockbuddy.core.research.domain.WatchlistNewsFeedView;
import com.stockbuddy.core.research.service.ResearchWorkspaceService;
import com.stockbuddy.core.security.UserContext;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 研究栏目（N-03）：自选动态与主题发现。所有读写都绑定当前登录用户。
 */
@RestController
@RequestMapping("/api/v2/research")
public class ResearchWorkspaceController {

    private final ResearchWorkspaceService workspaceService;

    public ResearchWorkspaceController(ResearchWorkspaceService workspaceService) {
        this.workspaceService = workspaceService;
    }

    @GetMapping("/watchlist-news")
    public ApiResponse<WatchlistNewsFeedView> watchlistNews(
            @RequestParam(defaultValue = "6") int perItem) {
        return ApiResponse.ok(workspaceService.watchlistNews(UserContext.requireUserId(), perItem));
    }

    @PostMapping("/watchlist-news/save")
    public ApiResponse<ResearchReportDetail> saveNewsDigest(
            @Valid @RequestBody SaveNewsDigestRequest request) {
        return ApiResponse.ok(workspaceService.saveNewsDigest(UserContext.requireUserId(), request));
    }

    @GetMapping("/discovery")
    public ApiResponse<DiscoveryView> discover(@RequestParam(required = false) String theme) {
        return ApiResponse.ok(workspaceService.discover(UserContext.requireUserId(), theme));
    }

    @PostMapping("/discovery/save")
    public ApiResponse<ResearchReportDetail> saveDiscovery(
            @Valid @RequestBody SaveDiscoveryRequest request) {
        return ApiResponse.ok(workspaceService.saveDiscovery(UserContext.requireUserId(), request));
    }
}
