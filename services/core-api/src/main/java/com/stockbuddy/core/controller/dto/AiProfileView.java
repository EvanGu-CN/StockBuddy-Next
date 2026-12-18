package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.AiProfile;

import java.time.LocalDateTime;

public record AiProfileView(
        Long id,
        String providerName,
        String apiBase,
        String modelName,
        String keyHint,
        boolean thinkingEnabled,
        boolean webSearchEnabled,
        boolean active,
        LocalDateTime updatedAt
) {

    public static AiProfileView from(AiProfile profile) {
        return from(profile, profile.getIsActive() != null && profile.getIsActive() == 1);
    }

    public static AiProfileView from(AiProfile profile, boolean active) {
        return new AiProfileView(profile.getId(), profile.getProviderName(), profile.getApiBase(),
                profile.getModelName(), profile.getKeyHint(),
                profile.getThinkingEnabled() != null && profile.getThinkingEnabled() == 1,
                profile.getWebSearchEnabled() != null && profile.getWebSearchEnabled() == 1,
                active,
                profile.getUpdatedAt());
    }
}
