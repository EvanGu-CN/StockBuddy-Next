package com.stockbuddy.core.domain.entity;

import lombok.Data;

/**
 * One row of the {@code stock_group_members} join table. It has a composite primary key,
 * so it is mapped through explicit mapper SQL instead of a MyBatis-Plus {@code BaseMapper}.
 */
@Data
public class StockGroupMember {

    private Long stockId;

    private Long groupId;
}
