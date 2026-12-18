package com.stockbuddy.core.research.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 发现机会：主题 → 候选清单。
 *
 * <p>候选池只来自调用者自己的自选、研报库与 A/H 双重上市清单，不冒充全市场扫描；
 * {@code universeNote} 会把这一点写在响应里，前端原样展示。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DiscoveryView(String theme,
                            List<Candidate> candidates,
                            int poolSize,
                            String universeNote,
                            List<String> suggestions) {

    public record Candidate(String market,
                            String secid,
                            String name,
                            boolean inWatchlist,
                            List<String> reasons,
                            String source) {
        public Candidate {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    public DiscoveryView {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
    }
}
