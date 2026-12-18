package com.stockbuddy.core.domain.entity;

import lombok.Data;

/**
 * One row of {@code system_settings}. Values are stored as text and parsed with explicit
 * bounds by the owning service — an out-of-range value falls back to the documented default.
 */
@Data
public class SystemSetting {

    private String settingKey;

    private String settingValue;
}
