package com.stockbuddy.core.common;

import java.util.regex.Pattern;

/**
 * A-share and HK entities are strictly separated by market and secid shape.
 */
public final class MarketValidator {

    public static final String A_SHARE = "A_SHARE";
    public static final String HK_STOCK = "HK_STOCK";

    private static final Pattern A_SHARE_SECID = Pattern.compile("^[012]\\.\\d{6}$");
    private static final Pattern HK_SECID = Pattern.compile("^116\\.\\d{5}$");

    private MarketValidator() {
    }

    public static String currencyOf(String market) {
        return switch (market) {
            case A_SHARE -> "CNY";
            case HK_STOCK -> "HKD";
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR, "不支持的市场类型: " + market);
        };
    }

    public static void validate(String market, String secid) {
        if (A_SHARE.equals(market)) {
            if (secid == null || !A_SHARE_SECID.matcher(secid).matches()) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "A 股 secid 必须形如 1.600519");
            }
            return;
        }
        if (HK_STOCK.equals(market)) {
            if (secid == null || !HK_SECID.matcher(secid).matches()) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "港股 secid 必须形如 116.00700");
            }
            return;
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "market 仅支持 A_SHARE 或 HK_STOCK");
    }
}
