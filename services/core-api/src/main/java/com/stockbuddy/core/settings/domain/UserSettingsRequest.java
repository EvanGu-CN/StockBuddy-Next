package com.stockbuddy.core.settings.domain;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * Batch upsert of free-form workspace preferences. A {@code null} value removes the key;
 * unknown keys are allowed (the preferences page owns its own vocabulary) but bounded in
 * count, key shape and serialised size by the service.
 */
public record UserSettingsRequest(
        @NotNull @Size(max = 100) Map<String, Object> settings) {
}
