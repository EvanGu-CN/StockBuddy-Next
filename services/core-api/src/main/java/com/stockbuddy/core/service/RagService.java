package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.controller.dto.RagDocumentView;
import com.stockbuddy.core.controller.dto.RagSearchHit;
import com.stockbuddy.core.controller.dto.RagSearchResponse;
import com.stockbuddy.core.controller.dto.RagSyncResultView;
import com.stockbuddy.core.domain.entity.RagDocument;
import com.stockbuddy.core.domain.mapper.RagDocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Authenticated RAG gateway: stores the uploaded file, forwards parsing/retrieval to the
 * Python ai-engine over HMAC, and keeps per-user document metadata.
 */
@Service
public class RagService {

    private static final Logger log = LoggerFactory.getLogger(RagService.class);
    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final Set<String> SOURCE_TYPES = Set.of(
            "ANNUAL_REPORT", "INTERIM_REPORT", "QUARTERLY_REPORT", "ANNOUNCEMENT", "OTHER");

    private final RagDocumentMapper documentMapper;
    private final AiEngineClient aiEngineClient;
    private final AiMetricsService metrics;
    private final ObjectMapper objectMapper;
    private final Path filesRoot;

    public RagService(RagDocumentMapper documentMapper,
                      AiEngineClient aiEngineClient,
                      AiMetricsService metrics,
                      ObjectMapper objectMapper,
                      @Value("${stockbuddy.files.root:./data/files}") String filesRoot) {
        this.documentMapper = documentMapper;
        this.aiEngineClient = aiEngineClient;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.filesRoot = Paths.get(filesRoot);
    }

    public RagDocumentView ingest(Long userId, String market, String secid, String stockName,
                                  String title, String sourceType, String fiscalPeriod,
                                  String sourceUrl, MultipartFile file) {
        MarketValidator.validate(market, secid);
        requireText(stockName, "stock_name 不能为空");
        requireText(title, "title 不能为空");
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请上传非空 PDF 文件");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "单文件不得超过 20MB");
        }
        String fileName = file.getOriginalFilename() == null ? "upload.pdf" : file.getOriginalFilename();
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "仅支持 PDF 文件");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "读取上传文件失败");
        }

        String contentHash = sha256(bytes);
        // scope doc_uid by user so two users uploading the same PDF never collide
        String docUid = sha256((userId + ":" + contentHash).getBytes(StandardCharsets.UTF_8));
        RagDocument existing = documentMapper.selectOne(new LambdaQueryWrapper<RagDocument>()
                .eq(RagDocument::getDocUid, docUid)
                .last("LIMIT 1"));
        if (existing != null && "PARSED".equals(existing.getStatus())) {
            return RagDocumentView.from(existing);
        }

        RagDocument document = existing != null ? existing : new RagDocument();
        document.setDocUid(docUid);
        document.setUserId(userId);
        document.setMarket(market);
        document.setSecid(secid);
        document.setStockName(stockName);
        document.setFiscalPeriod(fiscalPeriod);
        document.setSourceType(normalizeSourceType(sourceType));
        document.setTitle(title);
        document.setSourceUrl(sourceUrl);
        document.setFileName(fileName);
        document.setFileHash(contentHash);
        document.setStatus("PENDING");
        if (existing != null) {
            documentMapper.updateById(document);
        } else {
            documentMapper.insert(document);
        }
        persistFile(bytes, userId, docUid);

        Map<String, Object> payload = new HashMap<>();
        payload.put("doc_uid", docUid);
        payload.put("user_id", userId);
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("stock_name", stockName);
        payload.put("title", title);
        payload.put("source_type", document.getSourceType());
        payload.put("fiscal_period", fiscalPeriod);
        payload.put("file_name", fileName);
        payload.put("source_url", sourceUrl);
        payload.put("content_base64", Base64.getEncoder().encodeToString(bytes));

        try {
            Map<String, Object> response = aiEngineClient.ragIngest(payload);
            document.setPageCount(asInteger(response.get("pageCount")));
            document.setStatus("PARSED");
        } catch (RestClientResponseException ex) {
            document.setStatus("FAILED");
            documentMapper.updateById(document);
            int statusCode = ex.getStatusCode().value();
            log.warn("RAG ingest rejected by ai-engine: docUid={}, status={}", docUid, statusCode);
            if (ex.getStatusCode().is4xxClientError()) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, extractErrorDetail(ex));
            }
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "RAG 解析入库失败");
        } catch (RuntimeException ex) {
            document.setStatus("FAILED");
            documentMapper.updateById(document);
            log.error("RAG ingest failed: docUid={}", docUid, ex);
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "RAG 解析入库失败");
        }
        documentMapper.updateById(document);
        return RagDocumentView.from(document);
    }

    public List<RagDocumentView> list(Long userId) {
        return documentMapper.selectList(new LambdaQueryWrapper<RagDocument>()
                        .and(w -> w.eq(RagDocument::getUserId, userId).or().isNull(RagDocument::getUserId))
                        .orderByDesc(RagDocument::getId))
                .stream()
                .map(RagDocumentView::from)
                .toList();
    }

    public RagDocumentView get(Long userId, String docUid) {
        RagDocument document = documentMapper.selectOne(new LambdaQueryWrapper<RagDocument>()
                .eq(RagDocument::getDocUid, docUid)
                .last("LIMIT 1"));
        if (document == null || (document.getUserId() != null && !userId.equals(document.getUserId()))) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "文档不存在");
        }
        return RagDocumentView.from(document);
    }

    public RagSyncResultView syncFilings(Long userId, String market, String secid,
                                         String stockName, Integer maxDocs) {
        MarketValidator.validate(market, secid);
        requireText(stockName, "stockName 不能为空");
        int safeMaxDocs = maxDocs == null ? 3 : Math.max(1, Math.min(maxDocs, 5));
        Map<String, Object> payload = new HashMap<>();
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("stock_name", stockName.trim());
        payload.put("max_docs", safeMaxDocs);
        Map<String, Object> response;
        try {
            response = aiEngineClient.ragSyncFilings(payload);
        } catch (RestClientResponseException ex) {
            log.warn("RAG sync-filings rejected: userId={}, market={}, secid={}, status={}",
                    userId, market, secid, ex.getStatusCode().value());
            if (ex.getStatusCode().is4xxClientError()) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, extractErrorDetail(ex));
            }
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "官方财报同步失败");
        } catch (RuntimeException ex) {
            log.error("RAG sync-filings failed: userId={}, market={}, secid={}", userId, market, secid, ex);
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "官方财报同步失败");
        }
        if (response == null) {
            return new RagSyncResultView(market, secid, stockName, 0, 0, 0, 0, 0,
                    List.of(), List.of(), List.of());
        }
        return new RagSyncResultView(
                firstNonBlank(asString(response.get("market")), market),
                firstNonBlank(asString(response.get("secid")), secid),
                firstNonBlank(asString(response.get("stockName")), stockName),
                intOrZero(response.get("totalAvailable")),
                intOrZero(response.get("ingestedCount")),
                intOrZero(response.get("skippedCount")),
                intOrZero(response.get("failedCount")),
                intOrZero(response.get("elapsedMs")),
                parseSyncedItems(response.get("synced")),
                parseSyncedItems(response.get("skipped")),
                parseFailedItems(response.get("failed")));
    }

    private static int intOrZero(Object value) {
        Integer parsed = asInteger(value);
        return parsed == null ? 0 : parsed;
    }

    private static List<RagSyncResultView.SyncedItem> parseSyncedItems(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RagSyncResultView.SyncedItem> items = new ArrayList<>();
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> map) {
                items.add(new RagSyncResultView.SyncedItem(
                        asString(map.get("docUid")),
                        asString(map.get("title")),
                        asString(map.get("sourceType")),
                        asString(map.get("fiscalPeriod")),
                        asInteger(map.get("pageCount")),
                        asInteger(map.get("chunkCount")),
                        asString(map.get("reason"))));
            }
        }
        return items;
    }

    private static List<RagSyncResultView.FailedItem> parseFailedItems(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<RagSyncResultView.FailedItem> items = new ArrayList<>();
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> map) {
                items.add(new RagSyncResultView.FailedItem(
                        asString(map.get("title")),
                        asString(map.get("sourceType")),
                        asString(map.get("fiscalPeriod")),
                        asString(map.get("error"))));
            }
        }
        return items;
    }

    public RagSearchResponse search(Long userId, String query, String market, String secid, Integer topK) {
        MarketValidator.validate(market, secid);
        requireText(query, "检索内容不能为空");
        Map<String, Object> payload = new HashMap<>();
        payload.put("query", query);
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("top_k", topK == null ? 8 : Math.max(1, Math.min(topK, 20)));
        payload.put("user_id", userId);

        Map<String, Object> response = aiEngineClient.ragSearch(payload);
        List<RagSearchHit> hits = new ArrayList<>();
        Object rawItems = response == null ? null : response.get("items");
        if (rawItems instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    hits.add(new RagSearchHit(
                            asString(map.get("chunk_uid")),
                            asString(map.get("content")),
                            asDouble(map.get("score")),
                            asDouble(map.get("rerank_score")),
                            asStringList(map.get("rerank_reasons")),
                            asStringList(map.get("channels")),
                            asString(map.get("source_type")),
                            asString(map.get("fiscal_period")),
                            asString(map.get("as_of")),
                            asString(map.get("freshness")),
                            asInteger(map.get("age_days")),
                            asStringList(map.get("conflict_metrics")),
                            asInteger(map.get("page_no")),
                            asString(map.get("section_path")),
                            asBoolean(map.get("is_table")),
                            asString(map.get("market")),
                            asString(map.get("secid")),
                            asString(map.get("doc_uid")),
                            firstNonBlank(asString(map.get("document_title")), asString(map.get("title"))),
                            asString(map.get("file_name")),
                            asString(map.get("source_url"))));
                }
            }
        }
        hits = enrichDocMeta(userId, hits);
        RagSearchResponse.Retrieval retrieval = parseRetrieval(response);
        recordRetrievalMetrics(retrieval);
        return new RagSearchResponse(hits, hits.size(), retrieval);
    }

    private List<RagSearchHit> enrichDocMeta(Long userId, List<RagSearchHit> hits) {
        if (hits.isEmpty()) {
            return hits;
        }
        List<String> missingDocUids = hits.stream()
                .filter(hit -> (hit.documentTitle() == null || hit.documentTitle().isBlank())
                        && hit.docUid() != null && !hit.docUid().isBlank())
                .map(RagSearchHit::docUid)
                .distinct()
                .toList();
        if (missingDocUids.isEmpty()) {
            return hits;
        }
        List<RagDocument> docs = documentMapper.selectList(
                new LambdaQueryWrapper<RagDocument>()
                        .in(RagDocument::getDocUid, missingDocUids)
                        .and(w -> w.isNull(RagDocument::getUserId).or().eq(RagDocument::getUserId, userId)));
        if (docs == null || docs.isEmpty()) {
            return hits;
        }
        Map<String, RagDocument> byUid = new HashMap<>();
        for (RagDocument doc : docs) {
            if (doc.getDocUid() != null) {
                byUid.put(doc.getDocUid(), doc);
            }
        }
        List<RagSearchHit> enriched = new ArrayList<>(hits.size());
        for (RagSearchHit hit : hits) {
            if ((hit.documentTitle() == null || hit.documentTitle().isBlank()) && hit.docUid() != null) {
                RagDocument doc = byUid.get(hit.docUid());
                if (doc != null) {
                    enriched.add(new RagSearchHit(
                            hit.chunkUid(), hit.content(), hit.score(), hit.rerankScore(),
                            hit.rerankReasons(), hit.channels(), hit.sourceType(),
                            hit.fiscalPeriod(), hit.asOf(), hit.freshness(), hit.ageDays(),
                            hit.conflictMetrics(), hit.pageNo(), hit.sectionPath(),
                            hit.isTable(), hit.market(), hit.secid(), hit.docUid(),
                            firstNonBlank(doc.getTitle(), doc.getFileName()),
                            firstNonBlank(hit.fileName(), doc.getFileName()),
                            firstNonBlank(hit.sourceUrl(), doc.getSourceUrl())));
                    continue;
                }
            }
            enriched.add(hit);
        }
        return enriched;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b != null && !b.isBlank()) ? b : null;
    }

    private RagSearchResponse.Retrieval parseRetrieval(Map<String, Object> response) {
        Object raw = response == null ? null : response.get("retrieval");
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Integer poolSize = asInteger(map.get("poolSize"));
        return new RagSearchResponse.Retrieval(
                asIntegerMap(map.get("channels")),
                asIntegerMap(map.get("freshness")),
                asConflicts(map.get("conflicts")),
                poolSize == null ? 0 : poolSize,
                asDouble(map.get("topRerankScore")),
                asDouble(map.get("avgRerankScore")));
    }

    /** O-05：召回→融合→重排→时效性判断，每一步都落一个有界标签指标。 */
    private void recordRetrievalMetrics(RagSearchResponse.Retrieval retrieval) {
        if (retrieval == null) {
            return;
        }
        metrics.ragSearch();
        retrieval.channels().forEach(metrics::ragChannel);
        retrieval.freshness().forEach(metrics::ragFreshness);
        if (retrieval.topRerankScore() != null) {
            metrics.ragRerank("top", retrieval.topRerankScore());
        }
        if (retrieval.avgRerankScore() != null) {
            metrics.ragRerank("avg", retrieval.avgRerankScore());
        }
        metrics.ragConflicts(retrieval.conflicts().size());
    }

    private String extractErrorDetail(RestClientResponseException ex) {
        String body = ex.getResponseBodyAsString();
        if (body != null && !body.isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(body);
                JsonNode detail = root.get("detail");
                if (detail != null && detail.isTextual() && !detail.asText().isBlank()) {
                    return detail.asText();
                }
            } catch (Exception ignored) {
                // fall back to default message
            }
        }
        return "PDF 解析失败或无可提取内容";
    }

    private void persistFile(byte[] bytes, Long userId, String docUid) {
        try {
            Path directory = filesRoot.resolve(String.valueOf(userId));
            Files.createDirectories(directory);
            Files.write(directory.resolve(docUid + ".pdf"), bytes);
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "保存上传文件失败");
        }
    }

    private String normalizeSourceType(String sourceType) {
        if (sourceType == null) {
            return "OTHER";
        }
        String normalized = sourceType.toUpperCase(Locale.ROOT);
        return SOURCE_TYPES.contains(normalized) ? normalized : "OTHER";
    }

    private void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, message);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder builder = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                builder.append(Character.forDigit((value >> 4) & 0xF, 16));
                builder.append(Character.forDigit(value & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "哈希算法不可用");
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static List<String> asStringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object entry : list) {
            if (entry != null) {
                result.add(String.valueOf(entry));
            }
        }
        return result;
    }

    private static Map<String, Integer> asIntegerMap(Object value) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (!(value instanceof Map<?, ?> map)) {
            return result;
        }
        map.forEach((key, count) -> {
            Integer parsed = asInteger(count);
            if (key != null && parsed != null) {
                result.put(String.valueOf(key), parsed);
            }
        });
        return result;
    }

    private static List<RagSearchResponse.MetricConflict> asConflicts(Object value) {
        List<RagSearchResponse.MetricConflict> conflicts = new ArrayList<>();
        if (!(value instanceof List<?> list)) {
            return conflicts;
        }
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> map)) {
                continue;
            }
            List<RagSearchResponse.ConflictValue> values = new ArrayList<>();
            if (map.get("values") instanceof List<?> rawValues) {
                for (Object raw : rawValues) {
                    if (raw instanceof Map<?, ?> valueMap) {
                        values.add(new RagSearchResponse.ConflictValue(
                                asString(valueMap.get("value")),
                                asString(valueMap.get("asOf")),
                                asString(valueMap.get("chunkUid"))));
                    }
                }
            }
            conflicts.add(new RagSearchResponse.MetricConflict(
                    asString(map.get("metric")), asString(map.get("note")), values));
        }
        return conflicts;
    }

    private static Integer asInteger(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Double.valueOf(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return value == null ? null : Boolean.valueOf(String.valueOf(value));
    }
}
