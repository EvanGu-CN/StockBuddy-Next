package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.StockAlertState;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Composite-key mapper: all statements are explicit so the visitTier/dayCap columns are
 * written exactly as computed by {@code AlertScanService} (never skipped when null).
 */
public interface StockAlertStateMapper extends BaseMapper<StockAlertState> {

    @Select("SELECT * FROM stock_alert_states WHERE user_id = #{userId} AND stock_id = #{stockId}")
    StockAlertState selectOne(@Param("userId") Long userId, @Param("stockId") Long stockId);

    @Insert("INSERT INTO stock_alert_states (user_id, stock_id, buy_tier, sell_tier,"
            + " buy_notified_tier, sell_notified_tier, buy_notified_date, sell_notified_date,"
            + " near_buy_notified_date, near_sell_notified_date, last_price)"
            + " VALUES (#{userId}, #{stockId}, #{buyTier}, #{sellTier},"
            + " #{buyNotifiedTier}, #{sellNotifiedTier}, #{buyNotifiedDate}, #{sellNotifiedDate},"
            + " #{nearBuyNotifiedDate}, #{nearSellNotifiedDate}, #{lastPrice})")
    int insertState(StockAlertState state);

    @Update("UPDATE stock_alert_states SET buy_tier = #{buyTier}, sell_tier = #{sellTier},"
            + " buy_notified_tier = #{buyNotifiedTier}, sell_notified_tier = #{sellNotifiedTier},"
            + " buy_notified_date = #{buyNotifiedDate}, sell_notified_date = #{sellNotifiedDate},"
            + " near_buy_notified_date = #{nearBuyNotifiedDate},"
            + " near_sell_notified_date = #{nearSellNotifiedDate}, last_price = #{lastPrice}"
            + " WHERE user_id = #{userId} AND stock_id = #{stockId}")
    int updateState(StockAlertState state);

    /**
     * Ladder changes invalidate the whole crossing history of that stock: deleting the row
     * makes the next scan reseed the current zone instead of replaying old tiers.
     */
    @Delete("DELETE FROM stock_alert_states WHERE stock_id = #{stockId}")
    int deleteByStockId(@Param("stockId") Long stockId);
}
