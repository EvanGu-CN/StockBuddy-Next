package com.stockbuddy.core.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stockbuddy.core.domain.entity.AiOutboxEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface AiOutboxEventMapper extends BaseMapper<AiOutboxEvent> {

    @Update("UPDATE ai_outbox_events SET next_retry_at = #{leaseUntil}, updated_at = CURRENT_TIMESTAMP "
            + "WHERE event_id = #{eventId} AND status = 'NEW' AND next_retry_at <= #{now}")
    int claimLease(@Param("eventId") String eventId,
                   @Param("now") LocalDateTime now,
                   @Param("leaseUntil") LocalDateTime leaseUntil);

    @Update("UPDATE ai_outbox_events SET status = 'SENT', updated_at = CURRENT_TIMESTAMP "
            + "WHERE event_id = #{eventId} AND status = 'NEW'")
    int markSent(@Param("eventId") String eventId);

    @Update("UPDATE ai_outbox_events SET status = #{status}, retry_count = retry_count + 1, "
            + "next_retry_at = #{nextRetryAt}, last_error = #{lastError}, updated_at = CURRENT_TIMESTAMP "
            + "WHERE event_id = #{eventId}")
    int markFailed(@Param("eventId") String eventId,
                   @Param("status") String status,
                   @Param("nextRetryAt") LocalDateTime nextRetryAt,
                   @Param("lastError") String lastError);
}
