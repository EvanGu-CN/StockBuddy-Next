package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.StockPriceHistory;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface StockPriceHistoryMapper extends BaseMapper<StockPriceHistory> {
}
