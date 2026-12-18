package com.stockbuddy.core.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.EvalRunView;
import com.stockbuddy.core.domain.entity.AiEvalRun;
import com.stockbuddy.core.domain.mapper.AiEvalRunMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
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
    private final AiEngineClient aiEngineClient;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public EvalController(AiEvalRunMapper evalRunMapper, AiEngineClient aiEngineClient) {
        this.evalRunMapper = evalRunMapper;
        this.aiEngineClient = aiEngineClient;
    }

    @GetMapping("/runs")
    public ApiResponse<List<EvalRunView>> runs() {
        return ApiResponse.ok(evalRunMapper.selectList(new LambdaQueryWrapper<AiEvalRun>()
                        .orderByDesc(AiEvalRun::getId)
                        .last("LIMIT 30"))
                .stream().map(EvalRunView::from).toList());
    }

    @PostMapping("/run")
    public ApiResponse<EvalRunView> run() {
        if (!running.compareAndSet(false, true)) {
            throw new BusinessException(ErrorCode.CONFLICT, "离线评测正在运行，请稍后再试");
        }
        try {
            Map<String, Object> result = aiEngineClient.runEval();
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
