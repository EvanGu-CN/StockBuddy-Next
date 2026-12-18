package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Ask-DYP conversation. The optional {@code (contextMarket, contextSecid)} pair scopes both
 * RAG retrieval and the read-only quote snapshot — A and H entities never share a context.
 */
@Data
@TableName("research_conversations")
public class ResearchConversation {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String title;

    private String contextMarket;

    private String contextSecid;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
