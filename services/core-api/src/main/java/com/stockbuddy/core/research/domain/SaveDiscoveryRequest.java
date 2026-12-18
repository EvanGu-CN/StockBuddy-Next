package com.stockbuddy.core.research.domain;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 把一个候选存为成果（DISCOVERY）：保留主题、理由与候选池口径。 */
public record SaveDiscoveryRequest(
        @NotBlank @Size(max = 60) String theme,
        @NotBlank @Size(max = 20) String market,
        @NotBlank @Size(max = 20) String secid,
        @NotBlank @Size(max = 60) String name,
        List<String> reasons,
        @Size(max = 300) String universeNote
) {
}
