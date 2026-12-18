package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * BYOK / platform model profile. Only the Fernet ciphertext ever reaches MySQL;
 * plaintext API keys never cross the Java boundary into logs or responses.
 */
@Data
@TableName("ai_profiles")
public class AiProfile {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ownerUserId;

    private String providerName;

    private String apiBase;

    private String modelName;

    private String fallbackModel;

    private String apiKeyCiphertext;

    private String keyHint;

    private Integer thinkingEnabled;

    private Integer webSearchEnabled;

    private Integer isActive;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
