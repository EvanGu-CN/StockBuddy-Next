package com.stockbuddy.core.settings.controller;

import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.security.UserContext;
import com.stockbuddy.core.settings.domain.PriceLadderAutoRequest;
import com.stockbuddy.core.settings.domain.PriceLadderAutoView;
import com.stockbuddy.core.settings.domain.PriceLevelsRequest;
import com.stockbuddy.core.settings.domain.PriceLevelsView;
import com.stockbuddy.core.settings.domain.TradingSpaceSettingsRequest;
import com.stockbuddy.core.settings.domain.TradingSpaceSettingsView;
import com.stockbuddy.core.settings.domain.UserSettingsRequest;
import com.stockbuddy.core.settings.service.SettingsService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Per-user settings (F-05). Every endpoint is bound to {@link UserContext#requireUserId()};
 * there is no way to address another user's settings row.
 */
@RestController
@RequestMapping("/api/v2/user")
public class UserSettingsController {

    private final SettingsService settingsService;

    public UserSettingsController(SettingsService settingsService) {
        this.settingsService = settingsService;
    }

    @GetMapping("/price-levels")
    public ApiResponse<PriceLevelsView> priceLevels() {
        return ApiResponse.ok(settingsService.priceLevels(UserContext.requireUserId()));
    }

    @PutMapping("/price-levels")
    public ApiResponse<PriceLevelsView> savePriceLevels(@Valid @RequestBody PriceLevelsRequest request) {
        return ApiResponse.ok(settingsService.savePriceLevels(UserContext.requireUserId(),
                request.buyLevels(), request.sellLevels()));
    }

    @GetMapping("/trading-space-settings")
    public ApiResponse<TradingSpaceSettingsView> tradingSpace() {
        return ApiResponse.ok(settingsService.tradingSpace(UserContext.requireUserId()));
    }

    @PutMapping("/trading-space-settings")
    public ApiResponse<TradingSpaceSettingsView> saveTradingSpace(
            @Valid @RequestBody TradingSpaceSettingsRequest request) {
        return ApiResponse.ok(settingsService.saveTradingSpace(UserContext.requireUserId(),
                request.threshold1(), request.threshold2(), request.threshold3()));
    }

    @GetMapping("/price-ladder-auto")
    public ApiResponse<PriceLadderAutoView> ladderAuto() {
        return ApiResponse.ok(settingsService.ladderAuto(UserContext.requireUserId()));
    }

    @PutMapping("/price-ladder-auto")
    public ApiResponse<PriceLadderAutoView> saveLadderAuto(
            @Valid @RequestBody PriceLadderAutoRequest request) {
        return ApiResponse.ok(settingsService.saveLadderAuto(UserContext.requireUserId(),
                request.enabled(), request.mode(), request.stepPct()));
    }

    @GetMapping("/settings")
    public ApiResponse<Map<String, Object>> userSettings() {
        return ApiResponse.ok(settingsService.userSettings(UserContext.requireUserId()));
    }

    @PutMapping("/settings")
    public ApiResponse<Map<String, Object>> saveUserSettings(@Valid @RequestBody UserSettingsRequest request) {
        return ApiResponse.ok(settingsService.saveUserSettings(UserContext.requireUserId(), request.settings()));
    }
}
