package com.stockbuddy.core.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.controller.dto.PriceHistoryView;
import com.stockbuddy.core.controller.dto.RestoreRequest;
import com.stockbuddy.core.controller.dto.StockUpsertRequest;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.controller.dto.TrashStockView;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.service.WatchlistQuery;
import com.stockbuddy.core.service.WatchlistQueryService;
import com.stockbuddy.core.service.WatchlistService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v2/stocks")
public class WatchlistController {

    private final WatchlistService watchlistService;
    private final WatchlistQueryService watchlistQueryService;

    public WatchlistController(WatchlistService watchlistService, WatchlistQueryService watchlistQueryService) {
        this.watchlistService = watchlistService;
        this.watchlistQueryService = watchlistQueryService;
    }

    /**
     * Enhanced list (F-06). Without query parameters this answers exactly the pre-F-06
     * payload; {@code include=quote,decision,ai} adds the optional columns.
     *
     * <p>Both {@code groupId} and the legacy {@code group} alias are accepted because the
     * design document shows {@code group=3} while the task uses {@code groupId}.
     */
    @GetMapping
    public ApiResponse<List<StockView>> list(
            @RequestParam(name = "include", required = false) String include,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "group", required = false) Long groupAlias,
            @RequestParam(name = "tagId", required = false) Long tagId,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "sort", required = false) String sort) {
        Long userId = UserContext.requireUserId();
        WatchlistQuery query = WatchlistQuery.of(include, groupId != null ? groupId : groupAlias,
                tagId, q, sort);
        return ApiResponse.ok(watchlistQueryService.list(userId, query));
    }

    @PostMapping
    public ApiResponse<StockView> create(@Valid @RequestBody StockUpsertRequest request) {
        return ApiResponse.ok(watchlistService.create(UserContext.requireUserId(), request));
    }

    @PutMapping("/{id}")
    public ApiResponse<StockView> update(@PathVariable Long id, @Valid @RequestBody StockUpsertRequest request) {
        return ApiResponse.ok(watchlistService.update(UserContext.requireUserId(), id, request));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        watchlistService.delete(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }

    @GetMapping("/{id}/history")
    public ApiResponse<List<PriceHistoryView>> history(@PathVariable Long id) {
        return ApiResponse.ok(watchlistService.history(UserContext.requireUserId(), id));
    }

    @PostMapping("/{id}/restore")
    public ApiResponse<StockView> restore(@PathVariable Long id, @Valid @RequestBody RestoreRequest request) {
        return ApiResponse.ok(watchlistService.restore(UserContext.requireUserId(), id, request.historyId()));
    }

    // ------------------------------------------------------------------ recycle bin (F-02)

    @GetMapping("/trash")
    public ApiResponse<List<TrashStockView>> trash() {
        return ApiResponse.ok(watchlistService.trash(UserContext.requireUserId()));
    }

    @PostMapping("/{id}/restore-trash")
    public ApiResponse<StockView> restoreFromTrash(@PathVariable Long id) {
        return ApiResponse.ok(watchlistService.restoreFromTrash(UserContext.requireUserId(), id));
    }

    @DeleteMapping("/{id}/purge")
    public ApiResponse<Void> purge(@PathVariable Long id) {
        watchlistService.purge(UserContext.requireUserId(), id);
        return ApiResponse.ok();
    }
}
