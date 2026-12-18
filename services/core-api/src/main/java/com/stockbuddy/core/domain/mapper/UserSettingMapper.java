package com.stockbuddy.core.domain.mapper;

import com.stockbuddy.core.domain.entity.UserSetting;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * {@code user_settings} uses a composite primary key, so every statement is explicit.
 */
@Mapper
public interface UserSettingMapper {

    @Select("SELECT user_id, setting_key, value_json, updated_at FROM user_settings"
            + " WHERE user_id = #{userId} ORDER BY setting_key")
    List<UserSetting> selectByUser(@Param("userId") Long userId);

    @Select("SELECT user_id, setting_key, value_json, updated_at FROM user_settings"
            + " WHERE user_id = #{userId} AND setting_key = #{key}")
    UserSetting selectOne(@Param("userId") Long userId, @Param("key") String key);

    @Insert("INSERT INTO user_settings (user_id, setting_key, value_json) VALUES (#{userId}, #{key}, #{value})")
    int insert(@Param("userId") Long userId, @Param("key") String key, @Param("value") String value);

    @Update("UPDATE user_settings SET value_json = #{value} WHERE user_id = #{userId} AND setting_key = #{key}")
    int update(@Param("userId") Long userId, @Param("key") String key, @Param("value") String value);

    @Delete("DELETE FROM user_settings WHERE user_id = #{userId} AND setting_key = #{key}")
    int delete(@Param("userId") Long userId, @Param("key") String key);
}
