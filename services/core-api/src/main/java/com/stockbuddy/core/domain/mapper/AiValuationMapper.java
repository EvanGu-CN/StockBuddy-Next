package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.AiValuation;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AiValuationMapper extends BaseMapper<AiValuation> {

    /**
     * Newest valuation per {@code (market, secid)} for one user, resolved by max id so the
     * watchlist list never issues one query per row (F-06).
     */
    @Select("SELECT v.* FROM ai_valuations v"
            + " JOIN (SELECT market, secid, MAX(id) AS max_id FROM ai_valuations"
            + "       WHERE user_id = #{userId} GROUP BY market, secid) latest ON latest.max_id = v.id")
    List<AiValuation> selectLatestByUser(@Param("userId") Long userId);
}
