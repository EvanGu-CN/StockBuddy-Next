package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.Holding;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface HoldingMapper extends BaseMapper<Holding> {

    @Select("SELECT * FROM holdings WHERE id = #{id} FOR UPDATE")
    Holding selectForUpdate(@Param("id") Long id);

    @Select("SELECT * FROM holdings WHERE user_id = #{userId} AND market = #{market}"
            + " AND secid = #{secid}")
    Holding selectByNaturalKey(@Param("userId") Long userId, @Param("market") String market,
                               @Param("secid") String secid);
}
