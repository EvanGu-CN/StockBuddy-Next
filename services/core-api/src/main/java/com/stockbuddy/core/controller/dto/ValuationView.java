package com.stockbuddy.core.controller.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public record ValuationView(Long id, String market, String secid, String stockName, String currency,
                            BigDecimal weightedValue, String uncertainty, String structureStatus,
                            String scenariosJson, String citationsJson,
                            List<BigDecimal> referenceBuy, List<BigDecimal> referenceSell,
                            String tickRule, String sanitizedHtml, LocalDateTime createdAt,
                            String valuationMode, LocalDate dataAsOf, String engineVersion) {
}
