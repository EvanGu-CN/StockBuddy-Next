package com.stockbuddy.core.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Read model that travels with a watchlist row so the UI can render group chips and tags
 * without a second round trip.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record StockTaxonomy(List<GroupView> groups, List<TagView> tags) {

    public static final StockTaxonomy EMPTY = new StockTaxonomy(List.of(), List.of());

    public StockTaxonomy {
        groups = groups == null ? List.of() : List.copyOf(groups);
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
