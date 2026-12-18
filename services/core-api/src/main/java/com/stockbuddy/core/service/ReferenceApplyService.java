package com.stockbuddy.core.service;

import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.StockView;
import com.stockbuddy.core.domain.engine.ReferenceLadderEngine;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import org.springframework.stereotype.Service;

/**
 * Applies a stored valuation's reference ladder to a watchlist stock. This is the only
 * path that writes AI-derived prices, and it is triggered explicitly by the user.
 */
@Service
public class ReferenceApplyService {

    private final AiValuationMapper valuationMapper;
    private final ReferenceLadderService ladderService;
    private final WatchlistService watchlistService;

    public ReferenceApplyService(AiValuationMapper valuationMapper, ReferenceLadderService ladderService,
                                 WatchlistService watchlistService) {
        this.valuationMapper = valuationMapper;
        this.ladderService = ladderService;
        this.watchlistService = watchlistService;
    }

    public StockView apply(Long userId, Long valuationId, Long stockId) {
        AiValuation valuation = valuationMapper.selectById(valuationId);
        if (valuation == null || !userId.equals(valuation.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "估值结果不存在");
        }
        if (valuation.getWeightedValue() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "该估值缺少可应用的加权现值");
        }
        ReferenceLadderEngine.LadderResult ladder = ladderService.fromValuation(valuation, null);
        if (!ladder.derivable()) {
            // §7.3: never force a ladder out of an incomplete/stale/over-wide valuation
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "参考分档不可推导（" + ladder.rejectCode() + "）：" + String.join("；", ladder.reasons()));
        }
        return watchlistService.applyReferenceLadder(userId, stockId, ladder.buyPrices(), ladder.sellPrices());
    }
}
