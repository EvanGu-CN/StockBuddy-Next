package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockbuddy.core.domain.engine.TradingSpace;

import java.math.BigDecimal;

/**
 * 买卖空间 column of the enhanced watchlist (F-06).
 *
 * <p>{@code tone} is the lower-case grade ({@code low / normal / ample / check}) so the
 * frontend can map it to a colour without re-implementing the thresholds.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TradingSpaceView(BigDecimal value, String tone, String label, String hint) {

    public static TradingSpaceView of(TradingSpace space) {
        if (space == null) {
            return null;
        }
        String tone = space.level() == null ? null : space.level().toLowerCase();
        return new TradingSpaceView(space.spacePct(), tone, space.label(), space.hint());
    }
}
