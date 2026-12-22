package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.Alert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface AlertMapper extends BaseMapper<Alert> {

    @Select("SELECT COUNT(*) FROM alerts WHERE user_id = #{userId} AND read_at IS NULL AND is_demo = 0")
    int countUnread(@Param("userId") Long userId);

    @Update("UPDATE alerts SET read_at = CURRENT_TIMESTAMP"
            + " WHERE id = #{id} AND user_id = #{userId} AND read_at IS NULL AND is_demo = 0")
    int markRead(@Param("userId") Long userId, @Param("id") Long id);

    @Update("UPDATE alerts SET read_at = CURRENT_TIMESTAMP"
            + " WHERE user_id = #{userId} AND read_at IS NULL AND is_demo = 0")
    int markAllRead(@Param("userId") Long userId);
}
