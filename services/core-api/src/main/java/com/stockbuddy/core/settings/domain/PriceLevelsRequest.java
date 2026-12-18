package com.stockbuddy.core.settings.domain;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Enabled level counts. Reducing a count only puts the tail prices to sleep elsewhere —
 * this payload never carries a price.
 */
public record PriceLevelsRequest(
        @NotNull @Min(1) @Max(5) Integer buyLevels,
        @NotNull @Min(1) @Max(5) Integer sellLevels) {
}
