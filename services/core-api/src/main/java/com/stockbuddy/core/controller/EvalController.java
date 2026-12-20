package com.stockbuddy.core.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.EvalCaseView;
import com.stockbuddy.core.controller.dto.EvalRunView;
import com.stockbuddy.core.domain.entity.AiEvalCase;
import com.stockbuddy.core.domain.entity.AiEvalRun;
import com.stockbuddy.core.domain.mapper.AiEvalCaseMapper;
import com.stockbuddy.core.domain.mapper.AiEvalRunMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline eval history plus a one-click trigger (O-03).
 *
 * <p>The eval is a global, deterministic dry run: it uses a scripted LLM and an in-memory
 * retriever, so it never calls a paid model, charges points or touches watchlists. A local
 * {@link AtomicBoolean} rejects overlapping requests; the Python harness holds the same
 * guard across instances.
 */
@RestController
@RequestMapping("/api/v2/eval")
public class EvalController {

    private final AiEvalRunMapper evalRunMapper;
    private final AiEvalCaseMapper evalCaseMapper;
    private final AiEngineClient aiEngineClient;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public EvalController(AiEvalRunMapper evalRunMapper,
                          AiEvalCaseMapper evalCaseMapper,
                          AiEngineClient aiEngineClient) {
        this.evalRunMapper = evalRunMapper;
        this.evalCaseMapper = evalCaseMapper;
        this.aiEngineClient = aiEngineClient;
    }

    @GetMapping("/runs")
    public ApiResponse<List<EvalRunView>> runs() {
        return ApiResponse.ok(evalRunMapper.selectList(new LambdaQueryWrapper<AiEvalRun>()
                        .orderByDesc(AiEvalRun::getId)
                        .last("LIMIT 30"))
                .stream().map(EvalRunView::from).toList());
    }

    @GetMapping("/runs/{id:\\d+}/cases")
    public ApiResponse<List<EvalCaseView>> cases(@PathVariable Long id) {
        AiEvalRun run = evalRunMapper.selectById(id);
        if (run == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "评测记录不存在");
        }
        return ApiResponse.ok(evalCaseMapper.selectList(new LambdaQueryWrapper<AiEvalCase>()
                        .eq(AiEvalCase::getRunUid, run.getRunUid())
                        .orderByAsc(AiEvalCase::getId))
                .stream().map(EvalCaseView::from).toList());
    }

    @PostMapping("/run")
    public ApiResponse<EvalRunView> run(@RequestParam(defaultValue = "DRY_RUN") String mode,
                                        @RequestParam(required = false) Integer limit) {
        String normalizedMode = mode == null ? "DRY_RUN" : mode.trim().toUpperCase(Locale.ROOT);
        if (!"DRY_RUN".equals(normalizedMode) && !"LIVE".equals(normalizedMode)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "评测模式仅支持 DRY_RUN 或 LIVE");
        }
        Integer effectiveLimit = limit;
        if ("LIVE".equals(normalizedMode)) {
            effectiveLimit = limit == null ? 5 : limit;
            if (effectiveLimit < 1 || effectiveLimit > 10) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "在线抽检样本数必须在 1..10");
            }
        }
        if (!running.compareAndSet(false, true)) {
            throw new BusinessException(ErrorCode.CONFLICT, "评测正在运行，请稍后再试");
        }
        try {
            Map<String, Object> result = "DRY_RUN".equals(normalizedMode) && effectiveLimit == null
                    ? aiEngineClient.runEval()
                    : aiEngineClient.runEval(normalizedMode, effectiveLimit);
            if (Boolean.FALSE.equals(result.get("persisted"))) {
                throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "评测完成但结果未落库，请检查数据库连接");
            }
            AiEvalRun latest = evalRunMapper.selectOne(new LambdaQueryWrapper<AiEvalRun>()
                    .orderByDesc(AiEvalRun::getId)
                    .last("LIMIT 1"));
            if (latest == null) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR, "评测完成但未找到结果");
            }
            return ApiResponse.ok(EvalRunView.from(latest));
        } finally {
            running.set(false);
        }
    }
}
