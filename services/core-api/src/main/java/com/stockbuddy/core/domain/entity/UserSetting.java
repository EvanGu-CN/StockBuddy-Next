package com.stockbuddy.core.domain.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * One free-form user preference (design doc §5.2 {@code user_settings}). The table has a
 * composite primary key {@code (user_id, setting_key)}, so it is read and written through
 * explicit mapper SQL rather than the MyBatis-Plus single-id API.
 */
@Data
public class UserSetting {

    private Long userId;

    private String settingKey;

    private String valueJson;

    private LocalDateTime updatedAt;
}
