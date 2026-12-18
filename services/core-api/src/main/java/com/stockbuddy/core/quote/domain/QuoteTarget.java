package com.stockbuddy.core.quote.domain;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One quote target. Identity is always the {@code (market, secid)} pair:
 * the same company listed in both A-share and HK markets yields two targets.
 */
public record QuoteTarget(String market, String secid) {

    public QuoteTarget {
        MarketValidator.validate(market, secid);
    }

    public static QuoteTarget of(String market, String secid) {
        return new QuoteTarget(market, secid);
    }

    /**
     * Parses the public {@code targets=A_SHARE:1.601318,HK_STOCK:116.00700} form.
     */
    public static List<QuoteTarget> parse(String targets) {
        if (targets == null || targets.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "targets 不能为空");
        }
        List<QuoteTarget> parsed = new ArrayList<>();
        for (String raw : targets.split(",")) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            int separator = token.indexOf(':');
            if (separator <= 0 || separator == token.length() - 1) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "targets 格式应为 A_SHARE:1.601318,HK_STOCK:116.00700");
            }
            parsed.add(new QuoteTarget(token.substring(0, separator).trim(),
                    token.substring(separator + 1).trim()));
        }
        if (parsed.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "targets 不能为空");
        }
        return List.copyOf(parsed);
    }

    public String key() {
        return market + ":" + secid;
    }

    /** De-duplicates while preserving the caller's order. */
    public static List<QuoteTarget> distinct(List<QuoteTarget> targets, int maxTargets) {
        Set<String> seen = new LinkedHashSet<>();
        List<QuoteTarget> result = new ArrayList<>();
        for (QuoteTarget target : targets) {
            if (seen.add(target.key())) {
                result.add(target);
            }
        }
        if (result.size() > maxTargets) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "单次行情请求最多支持 " + maxTargets + " 个标的");
        }
        return List.copyOf(result);
    }
}
