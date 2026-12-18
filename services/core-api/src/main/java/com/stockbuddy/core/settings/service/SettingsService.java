package com.stockbuddy.core.settings.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.domain.engine.LadderSettings;
import com.stockbuddy.core.domain.engine.TradingSpaceThresholds;
import com.stockbuddy.core.domain.entity.SystemSetting;
import com.stockbuddy.core.domain.entity.UserPriceLadderAutoSettings;
import com.stockbuddy.core.domain.entity.UserPriceLevelSettings;
import com.stockbuddy.core.domain.entity.UserSetting;
import com.stockbuddy.core.domain.entity.UserTradingSpaceSettings;
import com.stockbuddy.core.domain.mapper.SystemSettingMapper;
import com.stockbuddy.core.domain.mapper.UserPriceLadderAutoSettingsMapper;
import com.stockbuddy.core.domain.mapper.UserPriceLevelSettingsMapper;
import com.stockbuddy.core.domain.mapper.UserSettingMapper;
import com.stockbuddy.core.domain.mapper.UserTradingSpaceSettingsMapper;
import com.stockbuddy.core.settings.domain.PriceLadderAutoView;
import com.stockbuddy.core.settings.domain.PriceLevelsView;
import com.stockbuddy.core.settings.domain.TradingSpaceSettingsView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Typed user settings and the system ladder parameters (design doc §5.2 V5 / §7.3 / 附录 A).
 *
 * <p>Reads are always "user override &gt; system default": a missing row never fails a
 * request, it simply answers the documented default with {@code custom=false}. Writes are
 * strictly scoped to the caller's {@code user_id}.
 *
 * <p>System values are parsed with explicit bounds; an out-of-range row falls back to the
 * default instead of silently changing every ladder in the system.
 */
@Service
public class SettingsService {

    public static final int DEFAULT_BUY_LEVELS = 4;
    public static final int DEFAULT_SELL_LEVELS = 3;
    public static final String DEFAULT_LADDER_MODE = "AUTO";
    public static final BigDecimal DEFAULT_LADDER_STEP_PCT = new BigDecimal("3.00");

    private static final Pattern SETTING_KEY = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final int MAX_SETTING_VALUE_CHARS = 4096;

    private final UserPriceLevelSettingsMapper priceLevelMapper;
    private final UserTradingSpaceSettingsMapper tradingSpaceMapper;
    private final UserPriceLadderAutoSettingsMapper ladderAutoMapper;
    private final UserSettingMapper userSettingMapper;
    private final SystemSettingMapper systemSettingMapper;
    private final ObjectMapper objectMapper;

    public SettingsService(UserPriceLevelSettingsMapper priceLevelMapper,
                           UserTradingSpaceSettingsMapper tradingSpaceMapper,
                           UserPriceLadderAutoSettingsMapper ladderAutoMapper,
                           UserSettingMapper userSettingMapper,
                           SystemSettingMapper systemSettingMapper,
                           ObjectMapper objectMapper) {
        this.priceLevelMapper = priceLevelMapper;
        this.tradingSpaceMapper = tradingSpaceMapper;
        this.ladderAutoMapper = ladderAutoMapper;
        this.userSettingMapper = userSettingMapper;
        this.systemSettingMapper = systemSettingMapper;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ ladder parameters

    /**
     * Effective §7.3 parameters for the reference ladder, read from {@code system_settings}.
     */
    public LadderSettings ladderSettings() {
        Map<String, String> raw = systemSettings();
        LadderSettings defaults = LadderSettings.DEFAULT;
        return new LadderSettings(
                intInRange(raw.get("valuation.ladderStaleDays"), defaults.staleDays(), 7, 365),
                decimalInRange(raw.get("valuation.ladderMarginPct"), defaults.baseMarginPct(), 0, 60),
                decimalInRange(raw.get("valuation.ladderMinGapPct"), defaults.minGapPct(), 0, 20),
                intInRange(raw.get("valuation.ladderMaxSpread"), defaults.maxSpread(), 2, 20),
                decimalInRange(raw.get("valuation.uncertaintyExtra.low"),
                        defaults.uncertaintyExtraLow(), 0, 40),
                decimalInRange(raw.get("valuation.uncertaintyExtra.medium"),
                        defaults.uncertaintyExtraMedium(), 0, 40),
                decimalInRange(raw.get("valuation.uncertaintyExtra.high"),
                        defaults.uncertaintyExtraHigh(), 0, 40),
                boolInRange(raw.get("valuation.allowHighUncertainty"), defaults.allowHighUncertainty()),
                defaults.buyStepMinPct(),
                defaults.buyStepMaxPct(),
                defaults.sellStepMinPct(),
                defaults.sellStepMaxPct(),
                5,
                5);
    }

    private Map<String, String> systemSettings() {
        Map<String, String> values = new LinkedHashMap<>();
        List<SystemSetting> rows = systemSettingMapper.selectAll();
        if (rows != null) {
            for (SystemSetting row : rows) {
                values.put(row.getSettingKey(), row.getSettingValue());
            }
        }
        return values;
    }

    private int intInRange(String raw, int fallback, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int value = new BigDecimal(raw.trim()).intValueExact();
            return value < min || value > max ? fallback : value;
        } catch (ArithmeticException | NumberFormatException ex) {
            return fallback;
        }
    }

    private BigDecimal decimalInRange(String raw, BigDecimal fallback, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            BigDecimal value = new BigDecimal(raw.trim());
            if (value.compareTo(BigDecimal.valueOf(min)) < 0
                    || value.compareTo(BigDecimal.valueOf(max)) > 0) {
                return fallback;
            }
            return value;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private boolean boolInRange(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim();
        if ("1".equals(value) || "true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("0".equals(value) || "false".equalsIgnoreCase(value)) {
            return false;
        }
        return fallback;
    }

    // ------------------------------------------------------------------ price levels

    public PriceLevelsView priceLevels(Long userId) {
        UserPriceLevelSettings row = priceLevelMapper.selectById(userId);
        if (row == null) {
            return new PriceLevelsView(DEFAULT_BUY_LEVELS, DEFAULT_SELL_LEVELS, false);
        }
        return new PriceLevelsView(clampLevels(row.getBuyLevels(), DEFAULT_BUY_LEVELS),
                clampLevels(row.getSellLevels(), DEFAULT_SELL_LEVELS), true);
    }

    @Transactional
    public PriceLevelsView savePriceLevels(Long userId, int buyLevels, int sellLevels) {
        if (buyLevels < 1 || buyLevels > 5 || sellLevels < 1 || sellLevels > 5) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "买卖启用档位数必须在 1..5");
        }
        UserPriceLevelSettings row = priceLevelMapper.selectById(userId);
        if (row == null) {
            row = new UserPriceLevelSettings();
            row.setUserId(userId);
            row.setBuyLevels(buyLevels);
            row.setSellLevels(sellLevels);
            priceLevelMapper.insert(row);
        } else {
            row.setBuyLevels(buyLevels);
            row.setSellLevels(sellLevels);
            row.setUpdatedAt(LocalDateTime.now());
            priceLevelMapper.updateById(row);
        }
        return new PriceLevelsView(buyLevels, sellLevels, true);
    }

    private int clampLevels(Integer value, int fallback) {
        if (value == null || value < 1 || value > 5) {
            return fallback;
        }
        return value;
    }

    // ------------------------------------------------------------------ trading space

    public TradingSpaceSettingsView tradingSpace(Long userId) {
        UserTradingSpaceSettings row = tradingSpaceMapper.selectById(userId);
        if (row == null) {
            return view(TradingSpaceThresholds.DEFAULT, false);
        }
        try {
            TradingSpaceThresholds thresholds = TradingSpaceThresholds.of(
                    row.getThreshold1(), row.getThreshold2(), row.getThreshold3());
            return view(thresholds, true);
        } catch (IllegalArgumentException ex) {
            return view(TradingSpaceThresholds.DEFAULT, false);
        }
    }

    @Transactional
    public TradingSpaceSettingsView saveTradingSpace(Long userId, BigDecimal t1, BigDecimal t2, BigDecimal t3) {
        TradingSpaceThresholds thresholds;
        try {
            thresholds = TradingSpaceThresholds.of(t1, t2, t3);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, ex.getMessage());
        }
        UserTradingSpaceSettings row = tradingSpaceMapper.selectById(userId);
        if (row == null) {
            row = new UserTradingSpaceSettings();
            row.setUserId(userId);
            row.setThreshold1(thresholds.low());
            row.setThreshold2(thresholds.normal());
            row.setThreshold3(thresholds.ample());
            tradingSpaceMapper.insert(row);
        } else {
            row.setThreshold1(thresholds.low());
            row.setThreshold2(thresholds.normal());
            row.setThreshold3(thresholds.ample());
            row.setUpdatedAt(LocalDateTime.now());
            tradingSpaceMapper.updateById(row);
        }
        return view(thresholds, true);
    }

    /**
     * User override when present, system default otherwise. Callers computing a decision
     * status must use this instead of hard-coding 20/30/50.
     */
    public TradingSpaceThresholds tradingSpaceThresholds(Long userId) {
        UserTradingSpaceSettings row = userId == null ? null : tradingSpaceMapper.selectById(userId);
        if (row == null) {
            return TradingSpaceThresholds.DEFAULT;
        }
        try {
            return TradingSpaceThresholds.of(row.getThreshold1(), row.getThreshold2(), row.getThreshold3());
        } catch (IllegalArgumentException ex) {
            return TradingSpaceThresholds.DEFAULT;
        }
    }

    private TradingSpaceSettingsView view(TradingSpaceThresholds thresholds, boolean custom) {
        return new TradingSpaceSettingsView(thresholds.low(), thresholds.normal(), thresholds.ample(),
                custom, "空间 < " + thresholds.low().toPlainString() + "% 为不足，<="
                + thresholds.normal().toPlainString() + "% 为合理，<=" + thresholds.ample().toPlainString()
                + "% 为充足，超过则需检查跨度");
    }

    // ------------------------------------------------------------------ automatic ladder

    public PriceLadderAutoView ladderAuto(Long userId) {
        UserPriceLadderAutoSettings row = ladderAutoMapper.selectById(userId);
        if (row == null) {
            return new PriceLadderAutoView(true, DEFAULT_LADDER_MODE, DEFAULT_LADDER_STEP_PCT, false);
        }
        return new PriceLadderAutoView(
                row.getEnabled() != null && row.getEnabled() == 1,
                row.getMode() == null ? DEFAULT_LADDER_MODE : row.getMode(),
                row.getStepPct() == null ? DEFAULT_LADDER_STEP_PCT : row.getStepPct(),
                true);
    }

    @Transactional
    public PriceLadderAutoView saveLadderAuto(Long userId, boolean enabled, String mode, BigDecimal stepPct) {
        if (!"AUTO".equals(mode) && !"FIXED".equals(mode)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "mode 仅支持 AUTO 或 FIXED");
        }
        if (stepPct == null || stepPct.compareTo(new BigDecimal("0.5")) < 0
                || stepPct.compareTo(new BigDecimal("20.0")) > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "stepPct 必须在 0.5 ~ 20 之间");
        }
        BigDecimal step = stepPct.setScale(2, java.math.RoundingMode.HALF_UP);
        UserPriceLadderAutoSettings row = ladderAutoMapper.selectById(userId);
        if (row == null) {
            row = new UserPriceLadderAutoSettings();
            row.setUserId(userId);
            row.setEnabled(enabled ? 1 : 0);
            row.setMode(mode);
            row.setStepPct(step);
            ladderAutoMapper.insert(row);
        } else {
            row.setEnabled(enabled ? 1 : 0);
            row.setMode(mode);
            row.setStepPct(step);
            row.setUpdatedAt(LocalDateTime.now());
            ladderAutoMapper.updateById(row);
        }
        return new PriceLadderAutoView(enabled, mode, step, true);
    }

    // ------------------------------------------------------------------ free-form settings

    public Map<String, Object> userSettings(Long userId) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (UserSetting row : userSettingMapper.selectByUser(userId)) {
            values.put(row.getSettingKey(), readJson(row.getValueJson()));
        }
        return values;
    }

    @Transactional
    public Map<String, Object> saveUserSettings(Long userId, Map<String, Object> settings) {
        if (settings == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "settings 不能为空");
        }
        for (Map.Entry<String, Object> entry : settings.entrySet()) {
            String key = entry.getKey();
            if (key == null || !SETTING_KEY.matcher(key).matches()) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "settingKey 仅允许 1~64 位字母数字与 . _ -：" + key);
            }
            if (entry.getValue() == null) {
                userSettingMapper.delete(userId, key);
                continue;
            }
            String json;
            try {
                json = objectMapper.writeValueAsString(entry.getValue());
            } catch (JsonProcessingException ex) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "settingValue 无法序列化：" + key);
            }
            if (json.length() > MAX_SETTING_VALUE_CHARS) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "settingValue 超过 4KB：" + key);
            }
            if (userSettingMapper.selectOne(userId, key) == null) {
                userSettingMapper.insert(userId, key, json);
            } else {
                userSettingMapper.update(userId, key, json);
            }
        }
        return userSettings(userId);
    }

    private Object readJson(String json) {
        if (json == null) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node == null) {
                return null;
            }
            if (node.isTextual()) {
                return node.asText();
            }
            if (node.isNumber()) {
                return node.numberValue();
            }
            if (node.isBoolean()) {
                return node.booleanValue();
            }
            return objectMapper.convertValue(node, Object.class);
        } catch (JsonProcessingException ex) {
            return json;
        }
    }
}
