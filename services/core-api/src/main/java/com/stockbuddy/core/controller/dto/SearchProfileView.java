package com.stockbuddy.core.controller.dto;

import com.stockbuddy.core.domain.entity.SearchProfile;

import java.time.LocalDateTime;

public record SearchProfileView(
        Long id,
        String providerName,
        String providerType,
        String apiBase,
        String searchTopic,
        String keyHint,
        boolean active,
        LocalDateTime updatedAt
) {

    public static SearchProfileView from(SearchProfile profile) {
        return from(profile, profile.getIsActive() != null && profile.getIsActive() == 1);
    }

    public static SearchProfileView from(SearchProfile profile, boolean active) {
        return new SearchProfileView(
                profile.getId(),
                profile.getProviderName(),
                profile.getProviderType(),
                profile.getApiBase(),
                profile.getSearchTopic(),
                profile.getKeyHint(),
                active,
                profile.getUpdatedAt()
        );
    }
}
