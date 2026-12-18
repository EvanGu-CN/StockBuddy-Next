package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.HoldingTransaction;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;

@Mapper
public interface HoldingTransactionMapper extends BaseMapper<HoldingTransaction> {

    @Select("SELECT * FROM holding_transactions WHERE id = #{id} FOR UPDATE")
    HoldingTransaction selectForUpdate(@Param("id") Long id);

    @Select("SELECT * FROM holding_transactions WHERE user_id = #{userId}"
            + " ORDER BY trade_date ASC, id ASC")
    List<HoldingTransaction> selectByUserOrdered(@Param("userId") Long userId);

    @Select("SELECT * FROM holding_transactions WHERE user_id = #{userId} AND currency = #{currency}"
            + " ORDER BY trade_date ASC, id ASC")
    List<HoldingTransaction> selectByUserAndCurrency(@Param("userId") Long userId,
                                                     @Param("currency") String currency);

    @Select("SELECT * FROM holding_transactions WHERE user_id = #{userId} AND holding_id = #{holdingId}"
            + " ORDER BY trade_date ASC, id ASC")
    List<HoldingTransaction> selectByHoldingOrdered(@Param("userId") Long userId,
                                                    @Param("holdingId") Long holdingId);

    @Select("SELECT * FROM holding_transactions WHERE user_id = #{userId}"
            + " ORDER BY trade_date DESC, id DESC")
    List<HoldingTransaction> selectByUserNewestFirst(@Param("userId") Long userId);

    @Update("UPDATE holding_transactions SET realized_pnl = #{realizedPnl} WHERE id = #{id}")
    int updateRealizedPnl(@Param("id") Long id, @Param("realizedPnl") BigDecimal realizedPnl);
}
