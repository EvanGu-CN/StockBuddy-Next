package com.stockbuddy.core.settings.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/** Effective automatic-ladder preference; {@code custom=false} means the defaults apply. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PriceLadderAutoView(boolean enabled, String mode, BigDecimal stepPct, boolean custom) {
}
