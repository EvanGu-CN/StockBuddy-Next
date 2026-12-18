package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * A/H dual-listing reference row. Both sides stay independent entities: this only tells
 * the premium calculator which two listings to compare.
 */
@Data
@TableName("ah_pairs")
public class AhPair {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String aMarket;

    private String aSecid;

    private String hMarket;

    private String hSecid;

    private String companyName;

    private Integer verified;

    private LocalDateTime createdAt;
}
