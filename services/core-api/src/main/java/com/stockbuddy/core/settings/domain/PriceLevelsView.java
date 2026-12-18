package com.stockbuddy.core.settings.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code custom=false} means the user never saved an override and the system defaults
 * (4 buy / 3 sell) are in force.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PriceLevelsView(int buyLevels, int sellLevels, boolean custom) {
}
