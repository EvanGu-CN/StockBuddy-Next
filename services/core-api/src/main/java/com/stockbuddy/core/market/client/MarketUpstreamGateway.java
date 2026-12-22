package com.stockbuddy.core.market.client;

import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.market.config.MarketProperties;
import com.stockbuddy.core.market.domain.IndexCatalog;
import com.stockbuddy.core.market.domain.IndexQuoteView;
import com.stockbuddy.core.market.domain.IndexValuationView;
import com.stockbuddy.core.market.domain.MarketSectorView;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Signed calls to the Python market-data contracts, guarded by a breaker and a hard
 * wall-clock timeout.
 *
 * <p>Transport failures throw {@link BusinessException} so the caller can degrade to the
 * persisted snapshot; a source that answers with an explicit {@code error} is data, not an
 * exception, and is passed through untouched.
 */
@Component
public class MarketUpstreamGateway {

    public record ValuationUpstream(String source, String fetchedAt, String error,
                                    List<IndexValuationView.SeriesPoint> items) {
    }

    public record BreadthUpstream(String source,
                                  String fetchedAt,
                                  String asOf,
                                  String tradeDate,
                                  Integer total,
                                  Integer up,
                                  Integer down,
                                  Integer flat,
                                  Integer unknown,
                                  Integer limitUp,
                                  Integer limitDown,
                                  String method,
                                  String error) {
        public BreadthUpstream(String source, String fetchedAt, String tradeDate,
                               Integer total, Integer up, Integer down, Integer flat,
                               Integer unknown, Integer limitUp, Integer limitDown,
                               String method, String error) {
            this(source, fetchedAt, null, tradeDate, total, up, down, flat, unknown,
                    limitUp, limitDown, method, error);
        }
    }

    public record SectorUpstream(String source, String fetchedAt, String error,
                                 List<MarketSectorView.SectorRow> gainers,
                                 List<MarketSectorView.SectorRow> losers,
                                 List<MarketSectorView.SectorRow> inflows) {
    }

    private final AiEngineClient aiEngineClient;
    private final MarketProperties properties;
    private final ExecutorService executor;

    public MarketUpstreamGateway(AiEngineClient aiEngineClient, MarketProperties properties,
                                 @Qualifier("marketUpstreamExecutor") ExecutorService executor) {
        this.aiEngineClient = aiEngineClient;
        this.properties = properties;
        this.executor = executor;
    }

    @CircuitBreaker(name = "marketUpstream")
    public List<IndexQuoteView> indices(List<String> codes) {
        return await(executor.submit(() -> parseIndices(aiEngineClient.marketIndices(
                Map.of("codes", codes)))), "指数快照获取超时");
    }

    @CircuitBreaker(name = "marketUpstream")
    public ValuationUpstream indexValuation(String indexCode, int years) {
        return await(executor.submit(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("index_code", indexCode);
            body.put("years", years);
            return parseValuation(aiEngineClient.indexValuationHistory(body));
        }), "指数估值获取超时");
    }

    @CircuitBreaker(name = "marketUpstream")
    public BreadthUpstream breadth(String tradeDate) {
        return await(executor.submit(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("trade_date", tradeDate);
            return parseBreadth(aiEngineClient.marketBreadth(body));
        }), "涨跌家数获取超时");
    }

    @CircuitBreaker(name = "marketUpstream")
    public SectorUpstream sectors(int top) {
        return await(executor.submit(() -> parseSectors(aiEngineClient.marketSectors(
                Map.of("top", top)))), "行业板块获取超时");
    }

    private <T> T await(Future<T> future, String timeoutMessage) {
        try {
            return future.get(properties.getUpstreamTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, timeoutMessage);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "数据源请求被中断");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "数据源请求失败");
        }
    }

    @SuppressWarnings("unchecked")
    private List<IndexQuoteView> parseIndices(Map<String, Object> response) {
        List<IndexQuoteView> views = new ArrayList<>();
        for (Object element : itemsOf(response)) {
            Map<String, Object> item = (Map<String, Object>) element;
            String code = text(item.get("code"));
            IndexCatalog.IndexMeta meta = IndexCatalog.find(code).orElse(null);
            if (meta == null) {
                continue; // never surface a code outside the whitelist
            }
            views.add(new IndexQuoteView(
                    meta.code(),
                    meta.emSecid(),
                    meta.region(),
                    text(item.get("name")) == null ? meta.name() : text(item.get("name")),
                    meta.currency(),
                    decimal(item.get("last")),
                    decimal(item.get("change")),
                    decimal(item.get("changePct")),
                    decimal(item.get("open")),
                    decimal(item.get("high")),
                    decimal(item.get("low")),
                    decimal(item.get("prevClose")),
                    decimal(item.get("turnover")),
                    text(item.get("asOf")),
                    text(item.get("error"))));
        }
        return views;
    }

    @SuppressWarnings("unchecked")
    private ValuationUpstream parseValuation(Map<String, Object> response) {
        List<IndexValuationView.SeriesPoint> points = new ArrayList<>();
        for (Object element : itemsOf(response)) {
            Map<String, Object> item = (Map<String, Object>) element;
            String tradeDate = text(item.get("tradeDate"));
            if (tradeDate == null) {
                continue;
            }
            points.add(new IndexValuationView.SeriesPoint(tradeDate,
                    decimal(item.get("close")), decimal(item.get("peg"))));
        }
        return new ValuationUpstream(text(response, "source"), text(response, "fetchedAt"),
                text(response, "error"), points);
    }

    private BreadthUpstream parseBreadth(Map<String, Object> response) {
        return new BreadthUpstream(
                text(response, "source"),
                text(response, "fetchedAt"),
                text(response, "asOf"),
                text(response, "tradeDate"),
                integer(response, "total"),
                integer(response, "up"),
                integer(response, "down"),
                integer(response, "flat"),
                integer(response, "unknown"),
                integer(response, "limitUp"),
                integer(response, "limitDown"),
                text(response, "method"),
                text(response, "error"));
    }

    @SuppressWarnings("unchecked")
    private SectorUpstream parseSectors(Map<String, Object> response) {
        List<MarketSectorView.SectorRow> gainers = new ArrayList<>();
        List<MarketSectorView.SectorRow> losers = new ArrayList<>();
        List<MarketSectorView.SectorRow> inflows = new ArrayList<>();
        for (Object element : itemsOf(response)) {
            Map<String, Object> item = (Map<String, Object>) element;
            String code = text(item.get("code"));
            String name = text(item.get("name"));
            if (code == null || name == null) {
                continue;
            }
            MarketSectorView.SectorRow row = new MarketSectorView.SectorRow(
                    code, name, integer(item, "rank"), decimal(item.get("last")),
                    decimal(item.get("changePct")), decimal(item.get("marketCap")),
                    decimal(item.get("mainNetInflow")));
            String kind = text(item.get("kind"));
            if ("LOSER".equals(kind)) {
                losers.add(row);
            } else if ("INFLOW".equals(kind)) {
                inflows.add(row);
            } else {
                gainers.add(row);
            }
        }
        return new SectorUpstream(text(response, "source"), text(response, "fetchedAt"),
                text(response, "error"), gainers, losers, inflows);
    }

    private static List<Object> itemsOf(Map<String, Object> response) {
        if (response == null) {
            return List.of();
        }
        Object raw = response.get("items");
        return raw instanceof List<?> list ? List.copyOf(list) : List.of();
    }

    private static String text(Map<String, Object> source, String key) {
        return source == null ? null : text(source.get(key));
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equals(text) ? null : text;
    }

    private static Integer integer(Map<String, Object> source, String key) {
        Object value = source == null ? null : source.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return null; // a value the source did not publish stays null, never 0
        }
    }
}
