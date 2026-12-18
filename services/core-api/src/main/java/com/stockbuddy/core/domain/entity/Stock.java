package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("stocks")
public class Stock {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String name;

    private String market;

    private String secid;

    private String currency;

    private Integer buyLevelsCount;

    private Integer sellLevelsCount;

    @TableField("buy_price_1")
    private BigDecimal buyPrice1;
    @TableField("buy_price_2")
    private BigDecimal buyPrice2;
    @TableField("buy_price_3")
    private BigDecimal buyPrice3;
    @TableField("buy_price_4")
    private BigDecimal buyPrice4;
    @TableField("buy_price_5")
    private BigDecimal buyPrice5;

    @TableField("sell_price_1")
    private BigDecimal sellPrice1;
    @TableField("sell_price_2")
    private BigDecimal sellPrice2;
    @TableField("sell_price_3")
    private BigDecimal sellPrice3;
    @TableField("sell_price_4")
    private BigDecimal sellPrice4;
    @TableField("sell_price_5")
    private BigDecimal sellPrice5;

    @TableLogic
    private Integer deleted;

    /**
     * Soft-delete timestamp kept for the recycle bin. {@code deleted} is the MyBatis-Plus
     * logic flag; this column preserves *when* the row was trashed.
     */
    private LocalDateTime deletedAt;

    /**
     * 1 = active row, NULL = recycled. The unique key
     * {@code uk_user_market_secid_active (user_id, market, secid, active_flag)} relies on
     * both MySQL and H2 allowing several NULLs, so any number of recycle-bin rows can
     * coexist for the same natural key while the active row stays unique.
     */
    private Integer activeFlag;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
