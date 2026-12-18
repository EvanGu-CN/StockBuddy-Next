package com.stockbuddy.core.domain.mapper;

import com.stockbuddy.core.domain.entity.SystemSetting;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface SystemSettingMapper {

    @Select("SELECT setting_key, setting_value FROM system_settings ORDER BY setting_key")
    List<SystemSetting> selectAll();

    @Select("SELECT setting_key, setting_value FROM system_settings WHERE setting_key = #{key}")
    SystemSetting selectByKey(@Param("key") String key);
}
