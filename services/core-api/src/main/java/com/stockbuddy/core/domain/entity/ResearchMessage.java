package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * One message of an Ask-DYP conversation. Assistant rows carry the real token usage and
 * citations reported by the provider, not an estimate.
 */
@Data
@TableName("research_messages")
public class ResearchMessage {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long conversationId;

    /** USER / ASSISTANT / SYSTEM */
    private String role;

    private String contentMd;

    private String sanitizedHtml;

    private String citationsJson;

    private Integer promptTokens;

    private Integer completionTokens;

    private String modelName;

    private LocalDateTime createdAt;
}
