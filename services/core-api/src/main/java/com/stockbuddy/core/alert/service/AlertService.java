package com.stockbuddy.core.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.alert.domain.AlertSettingsRequest;
import com.stockbuddy.core.alert.domain.AlertSettingsView;
import com.stockbuddy.core.alert.domain.AlertView;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.domain.entity.Alert;
import com.stockbuddy.core.domain.entity.UserAlertSettings;
import com.stockbuddy.core.domain.mapper.AlertMapper;
import com.stockbuddy.core.domain.mapper.UserAlertSettingsMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Alert inbox and user preferences (I-01). Every read/write is bound to the caller's
 * {@code user_id}; another user's alert id answers 404 instead of leaking existence.
 */
@Service
public class AlertService {

    private static final BigDecimal MIN_PCT = new BigDecimal("0.1");
    private static final BigDecimal MAX_PCT = new BigDecimal("20");
    private static final int MAX_MUTED = 200;

    private final AlertMapper alertMapper;
    private final UserAlertSettingsMapper settingsMapper;
    private final ObjectMapper objectMapper;

    public AlertService(AlertMapper alertMapper, UserAlertSettingsMapper settingsMapper,
                        ObjectMapper objectMapper) {
        this.alertMapper = alertMapper;
        this.settingsMapper = settingsMapper;
        this.objectMapper = objectMapper;
    }

    public List<AlertView> list(Long userId, boolean unreadOnly, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<Alert> rows = alertMapper.selectList(new LambdaQueryWrapper<Alert>()
                .eq(Alert::getUserId, userId)
                .eq(Alert::getIsDemo, false)
                .isNull(unreadOnly, Alert::getReadAt)
                .orderByDesc(Alert::getCreatedAt)
                .orderByDesc(Alert::getId)
                .last("LIMIT " + safeLimit));
        return rows.stream().map(AlertView::from).toList();
    }

    public int unreadCount(Long userId) {
        return alertMapper.countUnread(userId);
    }

    @Transactional
    public void markRead(Long userId, Long id) {
        Alert alert = alertMapper.selectById(id);
        if (alert == null || !userId.equals(alert.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "提醒不存在");
        }
        alertMapper.markRead(userId, id);
    }

    @Transactional
    public int markAllRead(Long userId) {
        return alertMapper.markAllRead(userId);
    }

    public AlertSettingsView settings(Long userId) {
        UserAlertSettings row = settingsMapper.selectById(userId);
        if (row == null) {
            return new AlertSettingsView(true, true, "1.00", List.of());
        }
        return new AlertSettingsView(
                row.getPriceEnabled() == null || row.getPriceEnabled() == 1,
                row.getNearTriggerEnabled() == null || row.getNearTriggerEnabled() == 1,
                row.getNearTriggerPct() == null ? "1.00" : row.getNearTriggerPct().toPlainString(),
                mutedIds(row));
    }

    @Transactional
    public AlertSettingsView updateSettings(Long userId, AlertSettingsRequest request) {
        if (request.nearTriggerPct() != null) {
            BigDecimal pct = request.nearTriggerPct();
            if (pct.compareTo(MIN_PCT) < 0 || pct.compareTo(MAX_PCT) > 0 || pct.scale() > 2) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "接近预警百分比必须在 0.1~20.0 之间且最多两位小数");
            }
        }
        if (request.mutedStockIds() != null && request.mutedStockIds().size() > MAX_MUTED) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "静音标的最多 200 个");
        }

        UserAlertSettings row = settingsMapper.selectById(userId);
        boolean create = row == null;
        if (create) {
            row = new UserAlertSettings();
            row.setUserId(userId);
            row.setPriceEnabled(1);
            row.setNearTriggerEnabled(1);
            row.setNearTriggerPct(new BigDecimal("1.00"));
        }
        if (request.priceEnabled() != null) {
            row.setPriceEnabled(request.priceEnabled() ? 1 : 0);
        }
        if (request.nearTriggerEnabled() != null) {
            row.setNearTriggerEnabled(request.nearTriggerEnabled() ? 1 : 0);
        }
        if (request.nearTriggerPct() != null) {
            row.setNearTriggerPct(request.nearTriggerPct().setScale(2, RoundingMode.UNNECESSARY));
        }
        if (request.mutedStockIds() != null) {
            List<Long> distinct = request.mutedStockIds().stream().filter(java.util.Objects::nonNull)
                    .distinct().toList();
            row.setMutedStockIds(writeJson(distinct));
        }
        if (create) {
            settingsMapper.insert(row);
        } else {
            settingsMapper.updateById(row);
        }
        return settings(userId);
    }

    /**
     * Parses the muted id JSON array. A malformed value degrades to an empty list instead of
     * silencing every alert by accident.
     */
    public List<Long> mutedIds(UserAlertSettings row) {
        if (row == null || row.getMutedStockIds() == null || row.getMutedStockIds().isBlank()) {
            return List.of();
        }
        String raw = row.getMutedStockIds().trim();
        if (raw.startsWith("\"")) {
            // H2 may wrap a setString JSON payload in a JSON string scalar
            try {
                raw = objectMapper.readValue(raw, String.class);
            } catch (JsonProcessingException ex) {
                return List.of();
            }
        }
        try {
            return objectMapper.readValue(raw, new TypeReference<List<Long>>() {
            });
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    private String writeJson(List<Long> ids) {
        try {
            return objectMapper.writeValueAsString(ids);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "静音标的序列化失败");
        }
    }
}
