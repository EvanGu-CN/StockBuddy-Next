package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.SearchProfile;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SearchProfileMapper extends BaseMapper<SearchProfile> {
}
