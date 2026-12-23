package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("ai_feedback")
public class AiFeedback {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ownerUserId;

    private String targetType;

    private String targetId;

    private String market;

    private String secid;

    private String stockName;

    private String rating;

    private String reasonTag;

    private String comment;

    private String promptSnippet;

    private String status;

    private Long evalCaseId;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
