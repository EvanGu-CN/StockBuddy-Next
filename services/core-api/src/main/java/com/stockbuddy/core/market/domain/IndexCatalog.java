package com.stockbuddy.core.market.domain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Fixed index whitelist (N-02).
 *
 * <p>An index is <b>not</b> a stock entity: it has no {@code (market, secid)} and must never
 * pass through {@code QuoteTarget} / {@code to_eastmoney_secid} validation, so it can not leak
 * into the watchlist, valuation or stock cache key space. The eastmoney id is carried
 * separately as {@code emSecid}.
 */
public final class IndexCatalog {

    public static final String REGION_CN = "CN";
    public static final String REGION_HK = "HK";
    public static final String REGION_US = "US";

    public record IndexMeta(String code, String emSecid, String region, String name, String currency) {
        public boolean isDomestic() {
            return REGION_CN.equals(region);
        }
    }

    private static final Map<String, IndexMeta> CATALOG = new LinkedHashMap<>();

    static {
        register("000001", "1.000001", REGION_CN, "上证指数", "CNY");
        register("399001", "0.399001", REGION_CN, "深证成指", "CNY");
        register("399006", "0.399006", REGION_CN, "创业板指", "CNY");
        register("000300", "1.000300", REGION_CN, "沪深300", "CNY");
        register("000016", "1.000016", REGION_CN, "上证50", "CNY");
        register("000905", "1.000905", REGION_CN, "中证500", "CNY");
        register("000852", "1.000852", REGION_CN, "中证1000", "CNY");
        register("HSI", "100.HSI", REGION_HK, "恒生指数", "HKD");
        register("DJIA", "100.DJIA", REGION_US, "道琼斯", "USD");
        register("NDX", "100.NDX", REGION_US, "纳斯达克", "USD");
        register("SPX", "100.SPX", REGION_US, "标普500", "USD");
    }

    private IndexCatalog() {
    }

    private static void register(String code, String emSecid, String region, String name, String currency) {
        CATALOG.put(code, new IndexMeta(code, emSecid, region, name, currency));
    }

    public static List<IndexMeta> all() {
        return List.copyOf(CATALOG.values());
    }

    public static List<IndexMeta> domestic() {
        return CATALOG.values().stream().filter(IndexMeta::isDomestic).toList();
    }

    public static List<IndexMeta> external() {
        return CATALOG.values().stream().filter(meta -> !meta.isDomestic()).toList();
    }

    public static List<String> codes() {
        return List.copyOf(CATALOG.keySet());
    }

    public static Optional<IndexMeta> find(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(CATALOG.get(code.trim().toUpperCase()));
    }
}
