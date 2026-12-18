package com.stockbuddy.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Per-user web search API profile. Only the Fernet ciphertext ever reaches MySQL;
 * plaintext API keys never cross the Java boundary into logs or responses.
 */
@Data
@TableName("search_profiles")
public class SearchProfile {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ownerUserId;

    private String providerName;

    private String providerType;

    private String apiBase;

    private String searchTopic;

    private String apiKeyCiphertext;

    private String keyHint;

    private Integer isActive;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
