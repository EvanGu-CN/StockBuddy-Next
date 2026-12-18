package com.stockbuddy.core.domain.mapper;

import com.stockbuddy.core.domain.entity.PortfolioCashAccount;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;

/**
 * Cash accounts have a composite key {@code (user_id, currency)}, so they use explicit SQL
 * instead of a {@code BaseMapper} single-id contract. Reads are always user scoped and
 * every write can take a row lock through {@link #selectForUpdate}.
 */
@Mapper
public interface PortfolioCashAccountMapper {

    @Select("SELECT user_id, currency, available_cash, updated_at FROM portfolio_cash_accounts"
            + " WHERE user_id = #{userId} ORDER BY currency")
    List<PortfolioCashAccount> selectByUser(@Param("userId") Long userId);

    @Select("SELECT user_id, currency, available_cash, updated_at FROM portfolio_cash_accounts"
            + " WHERE user_id = #{userId} AND currency = #{currency}")
    PortfolioCashAccount selectOne(@Param("userId") Long userId, @Param("currency") String currency);

    @Select("SELECT user_id, currency, available_cash, updated_at FROM portfolio_cash_accounts"
            + " WHERE user_id = #{userId} AND currency = #{currency} FOR UPDATE")
    PortfolioCashAccount selectForUpdate(@Param("userId") Long userId, @Param("currency") String currency);

    @Insert("INSERT INTO portfolio_cash_accounts (user_id, currency, available_cash)"
            + " VALUES (#{userId}, #{currency}, #{availableCash})")
    int insert(@Param("userId") Long userId, @Param("currency") String currency,
               @Param("availableCash") BigDecimal availableCash);

    @Update("UPDATE portfolio_cash_accounts SET available_cash = #{availableCash},"
            + " updated_at = CURRENT_TIMESTAMP WHERE user_id = #{userId} AND currency = #{currency}")
    int updateCash(@Param("userId") Long userId, @Param("currency") String currency,
                   @Param("availableCash") BigDecimal availableCash);
}
