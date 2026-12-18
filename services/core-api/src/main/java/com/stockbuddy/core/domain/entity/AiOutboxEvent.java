package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_outbox_events")
public class AiOutboxEvent {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String eventId;

    private String aggregateId;

    private String topic;

    private String messageKey;

    private String traceId;

    private String payloadJson;

    private String status;

    private Integer retryCount;

    private LocalDateTime nextRetryAt;

    private String lastError;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
