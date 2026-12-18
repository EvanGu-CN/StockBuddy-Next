package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.AiPointAccount;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;

@Mapper
public interface AiPointAccountMapper extends BaseMapper<AiPointAccount> {

    @Select("SELECT * FROM ai_point_accounts WHERE user_id = #{userId} FOR UPDATE")
    AiPointAccount selectForUpdate(@Param("userId") Long userId);

    @Update("UPDATE ai_point_accounts SET balance = #{balance}, period_start = #{periodStart}, "
            + "updated_at = CURRENT_TIMESTAMP WHERE user_id = #{userId}")
    int updateBalance(@Param("userId") Long userId,
                      @Param("balance") int balance,
                      @Param("periodStart") LocalDate periodStart);
}
