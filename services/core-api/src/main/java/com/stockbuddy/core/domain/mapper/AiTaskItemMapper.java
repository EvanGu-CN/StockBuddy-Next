package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.AiTaskItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AiTaskItemMapper extends BaseMapper<AiTaskItem> {

    /**
     * Idempotent refund CAS: only the first transition 0 -> 1 wins.
     */
    @Update("UPDATE ai_task_items SET refunded = 1, updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND refunded = 0")
    int markRefunded(@Param("id") Long id);

    @Update("UPDATE ai_task_items SET status = 'DISPATCHED', dispatched_at = CURRENT_TIMESTAMP, "
            + "updated_at = CURRENT_TIMESTAMP WHERE sub_task_id = #{subTaskId} AND status = 'PENDING'")
    int markDispatched(@Param("subTaskId") String subTaskId);

    @Update("UPDATE ai_task_items SET status = 'CANCELLED', finished_at = CURRENT_TIMESTAMP, "
            + "updated_at = CURRENT_TIMESTAMP WHERE batch_id = #{batchId} AND status = 'PENDING'")
    int cancelPending(@Param("batchId") String batchId);
}
