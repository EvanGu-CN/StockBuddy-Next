package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("ai_point_accounts")
public class AiPointAccount {

    @TableId(value = "user_id", type = IdType.INPUT)
    private Long userId;

    private Integer balance;

    private LocalDate periodStart;

    private LocalDateTime updatedAt;
}
