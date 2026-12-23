package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.common.MarketValidator;
import com.stockbuddy.core.controller.dto.FeedbackSummaryView;
import com.stockbuddy.core.controller.dto.FeedbackView;
import com.stockbuddy.core.controller.dto.SubmitFeedbackRequest;
import com.stockbuddy.core.domain.entity.AiEvalCase;
import com.stockbuddy.core.domain.entity.AiEvalRun;
import com.stockbuddy.core.domain.entity.AiFeedback;
import com.stockbuddy.core.domain.mapper.AiEvalCaseMapper;
import com.stockbuddy.core.domain.mapper.AiEvalRunMapper;
import com.stockbuddy.core.domain.mapper.AiFeedbackMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Online feedback capture & badcase-to-eval promotion flywheel.
 */
@Service
public class FeedbackService {

    public static final String BADCASE_RUN_UID = "badcase-pool";

    private static final Set<String> TARGET_TYPES = Set.of("VALUATION", "RESEARCH", "ASK_DYP");
    private static final Set<String> RATINGS = Set.of("UP", "DOWN");
    private static final Set<String> REASON_TAGS = Set.of(
            "NUMBER_ERROR", "MISSING_CITATION", "OVER_CONSERVATIVE", "OTHER");

    private final AiFeedbackMapper feedbackMapper;
    private final AiEvalRunMapper evalRunMapper;
    private final AiEvalCaseMapper evalCaseMapper;

    public FeedbackService(AiFeedbackMapper feedbackMapper,
                           AiEvalRunMapper evalRunMapper,
                           AiEvalCaseMapper evalCaseMapper) {
        this.feedbackMapper = feedbackMapper;
        this.evalRunMapper = evalRunMapper;
        this.evalCaseMapper = evalCaseMapper;
    }

    public FeedbackView submit(Long userId, SubmitFeedbackRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "反馈请求不能为空");
        }
        String targetType = normalizeEnum(req.targetType(), TARGET_TYPES, "targetType");
        String targetId = trimToNull(req.targetId(), 64);
        if (targetId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "targetId 不能为空");
        }
        String rating = normalizeEnum(req.rating(), RATINGS, "rating");

        String market = trimToNull(req.market(), 16);
        String secid = trimToNull(req.secid(), 20);
        if (market != null || secid != null) {
            if (market == null || secid == null) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "market 与 secid 必须成对提供");
            }
            market = market.toUpperCase(Locale.ROOT);
            MarketValidator.validate(market, secid);
        }

        String reasonTag = null;
        if ("DOWN".equals(rating)) {
            String rawReason = trimToNull(req.reasonTag(), 32);
            reasonTag = rawReason == null ? "OTHER" : normalizeEnum(rawReason, REASON_TAGS, "reasonTag");
        }

        String stockName = trimToNull(req.stockName(), 80);
        String comment = trimToNull(req.comment(), 500);
        String promptSnippet = trimToNull(req.promptSnippet(), 500);
        LocalDateTime now = LocalDateTime.now();

        AiFeedback existing = feedbackMapper.selectOne(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .eq(AiFeedback::getTargetType, targetType)
                .eq(AiFeedback::getTargetId, targetId));

        if (existing == null) {
            AiFeedback row = new AiFeedback();
            row.setOwnerUserId(userId);
            row.setTargetType(targetType);
            row.setTargetId(targetId);
            row.setMarket(market);
            row.setSecid(secid);
            row.setStockName(stockName);
            row.setRating(rating);
            row.setReasonTag(reasonTag);
            row.setComment(comment);
            row.setPromptSnippet(promptSnippet);
            row.setStatus("OPEN");
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            feedbackMapper.insert(row);
            return FeedbackView.from(row);
        }

        if (market != null) {
            existing.setMarket(market);
            existing.setSecid(secid);
        }
        if (stockName != null) {
            existing.setStockName(stockName);
        }
        existing.setRating(rating);
        existing.setReasonTag(reasonTag);
        existing.setComment(comment);
        if (promptSnippet != null) {
            existing.setPromptSnippet(promptSnippet);
        }
        existing.setUpdatedAt(now);
        feedbackMapper.updateById(existing);
        return FeedbackView.from(existing);
    }

    public FeedbackSummaryView list(Long userId, String ratingFilter, String targetTypeFilter) {
        String normalizedRating = trimToNull(ratingFilter, 8);
        if (normalizedRating != null) {
            normalizedRating = normalizeEnum(normalizedRating, RATINGS, "rating");
        }
        String normalizedType = trimToNull(targetTypeFilter, 24);
        if (normalizedType != null) {
            normalizedType = normalizeEnum(normalizedType, TARGET_TYPES, "targetType");
        }

        long totalCount = feedbackMapper.selectCount(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId));
        long upCount = feedbackMapper.selectCount(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .eq(AiFeedback::getRating, "UP"));
        long downCount = feedbackMapper.selectCount(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .eq(AiFeedback::getRating, "DOWN"));
        long promotedCount = feedbackMapper.selectCount(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .eq(AiFeedback::getStatus, "PROMOTED_EVAL"));

        LambdaQueryWrapper<AiFeedback> query = new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .orderByDesc(AiFeedback::getId)
                .last("LIMIT 100");
        if (normalizedRating != null) {
            query.eq(AiFeedback::getRating, normalizedRating);
        }
        if (normalizedType != null) {
            query.eq(AiFeedback::getTargetType, normalizedType);
        }

        List<FeedbackView> items = feedbackMapper.selectList(query)
                .stream()
                .map(FeedbackView::from)
                .toList();
        return new FeedbackSummaryView(totalCount, upCount, downCount, promotedCount, items);
    }

    public Map<String, FeedbackView> lookupMine(Long userId, String targetType, List<String> targetIds) {
        String normalizedType = normalizeEnum(targetType, TARGET_TYPES, "targetType");
        List<String> cleanIds = (targetIds == null ? List.<String>of() : targetIds).stream()
                .map(id -> trimToNull(id, 64))
                .filter(id -> id != null)
                .distinct()
                .limit(100)
                .toList();
        if (cleanIds.isEmpty()) {
            return Map.of();
        }
        List<AiFeedback> rows = feedbackMapper.selectList(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .eq(AiFeedback::getTargetType, normalizedType)
                .in(AiFeedback::getTargetId, cleanIds));
        Map<String, FeedbackView> result = new LinkedHashMap<>();
        for (AiFeedback row : rows) {
            result.put(row.getTargetId(), FeedbackView.from(row));
        }
        return result;
    }

    @Transactional
    public FeedbackView promoteToEval(Long userId, Long feedbackId) {
        AiFeedback fb = feedbackMapper.selectById(feedbackId);
        if (fb == null || !userId.equals(fb.getOwnerUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "反馈记录不存在");
        }
        if (!"DOWN".equals(fb.getRating())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "仅点踩（Badcase）反馈支持转为 Eval 用例");
        }
        if (fb.getMarket() == null || fb.getSecid() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未绑定 A/H 股标的的自由问答反馈无法转为股票 Eval 用例");
        }
        if ("PROMOTED_EVAL".equals(fb.getStatus()) && fb.getEvalCaseId() != null) {
            return FeedbackView.from(fb);
        }

        LocalDateTime now = LocalDateTime.now();
        AiEvalRun pool = evalRunMapper.selectOne(new LambdaQueryWrapper<AiEvalRun>()
                .eq(AiEvalRun::getRunUid, BADCASE_RUN_UID));
        if (pool == null) {
            pool = new AiEvalRun();
            pool.setRunUid(BADCASE_RUN_UID);
            pool.setMode("DRY_RUN");
            pool.setStrategy("feedback_badcase");
            pool.setDatasetName("user_badcases");
            pool.setEngineVersion("v2.0.0");
            pool.setStatus("DONE");
            pool.setTotalCases(0);
            pool.setOkCases(0);
            pool.setDegradedCases(0);
            pool.setFailedCases(0);
            pool.setStartedAt(now);
            pool.setFinishedAt(now);
            evalRunMapper.insert(pool);
        }

        AiEvalCase evalCase = new AiEvalCase();
        evalCase.setRunUid(BADCASE_RUN_UID);
        evalCase.setMarket(fb.getMarket());
        evalCase.setSecid(fb.getSecid());
        evalCase.setStockName(fb.getStockName() != null ? fb.getStockName() : fb.getSecid());
        evalCase.setCategory(fb.getReasonTag() != null ? fb.getReasonTag() : "BADCASE");
        evalCase.setStructureStatus("FAILED");
        evalCase.setRepairAttempts(0);
        evalCase.setDegraded(0);
        evalCase.setCitationCount(0);
        evalCase.setCreatedAt(now);
        evalCaseMapper.insert(evalCase);

        long totalInPool = evalCaseMapper.selectCount(new LambdaQueryWrapper<AiEvalCase>()
                .eq(AiEvalCase::getRunUid, BADCASE_RUN_UID));
        pool.setTotalCases((int) totalInPool);
        pool.setFailedCases((int) totalInPool);
        pool.setFinishedAt(now);
        evalRunMapper.updateById(pool);

        fb.setStatus("PROMOTED_EVAL");
        fb.setEvalCaseId(evalCase.getId());
        fb.setUpdatedAt(now);
        feedbackMapper.updateById(fb);
        return FeedbackView.from(fb);
    }

    public Map<String, Object> exportBadcaseEval(Long userId) {
        List<AiFeedback> rows = feedbackMapper.selectList(new LambdaQueryWrapper<AiFeedback>()
                .eq(AiFeedback::getOwnerUserId, userId)
                .eq(AiFeedback::getRating, "DOWN")
                .isNotNull(AiFeedback::getMarket)
                .isNotNull(AiFeedback::getSecid)
                .orderByDesc(AiFeedback::getId));

        List<Map<String, Object>> cases = rows.stream().map(row -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("market", row.getMarket());
            item.put("secid", row.getSecid());
            item.put("stockName", row.getStockName() != null ? row.getStockName() : row.getSecid());
            item.put("category", row.getReasonTag() != null ? row.getReasonTag() : "OTHER");
            item.put("targetType", row.getTargetType());
            item.put("targetId", row.getTargetId());
            item.put("reasonTag", row.getReasonTag());
            item.put("comment", row.getComment());
            item.put("promptSnippet", row.getPromptSnippet());
            item.put("status", row.getStatus());
            item.put("evalCaseId", row.getEvalCaseId());
            return item;
        }).toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dataset", "user_badcases");
        payload.put("exportedAt", LocalDateTime.now().toString());
        payload.put("count", cases.size());
        payload.put("cases", cases);
        return payload;
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String fieldName) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(value)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    fieldName + " 仅支持 " + String.join(" / ", allowed));
        }
        return value;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }
}
