package com.stockbuddy.core.domain.entity;

import lombok.Data;

/**
 * One row of the {@code stock_tag_assignments} join table (composite primary key).
 */
@Data
public class StockTagAssignment {

    private Long stockId;

    private Long tagId;
}
