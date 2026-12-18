package com.stockbuddy.core.controller.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record StockUpsertRequest(
        @NotBlank @Size(max = 80) String name,
        @NotBlank String market,
        @NotBlank @Size(max = 20) String secid,
        @Size(max = 40) String groupName,
        @NotNull @Min(1) @Max(5) Integer buyLevelsCount,
        @NotNull @Min(1) @Max(5) Integer sellLevelsCount,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal buyPrice1,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal buyPrice2,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal buyPrice3,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal buyPrice4,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal buyPrice5,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal sellPrice1,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal sellPrice2,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal sellPrice3,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal sellPrice4,
        @DecimalMin(value = "0.0", inclusive = false) BigDecimal sellPrice5) {
}
