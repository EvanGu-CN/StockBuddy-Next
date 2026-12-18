package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.AiProfileRequest;
import com.stockbuddy.core.controller.dto.AiProfileView;
import com.stockbuddy.core.domain.entity.AiProfile;
import com.stockbuddy.core.domain.mapper.AiProfileMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stores only the Fernet ciphertext returned by the ai-engine plus a masked key hint.
 *
 * <p>Exactly one profile per user is {@code is_active=1}: saving a profile activates it and
 * deactivates the others, so the model the user just configured is the one BYOK tasks use.
 */
@Service
public class AiProfileService {

    private final AiProfileMapper profileMapper;
    private final AiEngineClient aiEngineClient;

    public AiProfileService(AiProfileMapper profileMapper, AiEngineClient aiEngineClient) {
        this.profileMapper = profileMapper;
        this.aiEngineClient = aiEngineClient;
    }

    public List<AiProfileView> list(Long userId) {
        List<AiProfile> profiles = profileMapper.selectList(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId)
                .orderByAsc(AiProfile::getProviderName));
        // 唯一生效口径与 ai-engine pick_profile 一致：激活行中 (updated_at, id) 最大者
        AiProfile effective = profiles.stream()
                .filter(p -> p.getIsActive() != null && p.getIsActive() == 1)
                .max(Comparator
                        .comparing((AiProfile p) -> p.getUpdatedAt() == null ? LocalDateTime.MIN : p.getUpdatedAt())
                        .thenComparing(AiProfile::getId))
                .orElse(null);
        return profiles.stream()
                .map(p -> AiProfileView.from(p, effective != null && p.getId().equals(effective.getId())))
                .toList();
    }

    @Transactional
    public AiProfileView save(Long userId, AiProfileRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("api_key", request.apiKey());
        payload.put("provider", request.providerName());
        Map<String, Object> sealed;
        try {
            sealed = aiEngineClient.sealKey(payload);
        } catch (RuntimeException ex) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "密钥加密服务不可用");
        }
        Object ciphertext = sealed == null ? null : sealed.get("ciphertext");
        if (ciphertext == null || String.valueOf(ciphertext).isBlank()) {
            throw new BusinessException(ErrorCode.UPSTREAM_ERROR, "密钥加密失败");
        }
        String keyHint = sealed.get("key_hint") == null ? null : String.valueOf(sealed.get("key_hint"));

        AiProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId)
                .eq(AiProfile::getProviderName, request.providerName())
                .last("LIMIT 1"));
        boolean insert = profile == null;
        if (insert) {
            profile = new AiProfile();
            profile.setOwnerUserId(userId);
            profile.setProviderName(request.providerName());
        }
        profile.setApiBase(request.apiBase() == null || request.apiBase().isBlank()
                ? "https://api.deepseek.com/v1" : request.apiBase());
        profile.setModelName(request.modelName());
        profile.setApiKeyCiphertext(String.valueOf(ciphertext));
        profile.setKeyHint(keyHint);
        profile.setThinkingEnabled(Boolean.FALSE.equals(request.thinkingEnabled()) ? 0 : 1);
        profile.setWebSearchEnabled(Boolean.FALSE.equals(request.webSearchEnabled()) ? 0 : 1);
        profile.setIsActive(1);
        if (insert) {
            profileMapper.insert(profile);
        } else {
            profileMapper.updateById(profile);
        }
        // 保存即启用：停用该用户的其他配置，保证 BYOK 任务只会命中刚保存的这份
        deactivateOthers(userId, profile.getId());
        return AiProfileView.from(profile);
    }

    /** Switch the active profile without re-entering the API key. */
    @Transactional
    public AiProfileView activate(Long userId, String providerName) {
        AiProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId)
                .eq(AiProfile::getProviderName, providerName)
                .last("LIMIT 1"));
        if (profile == null) {
            // 越权或不存在一律 404，不泄露他人配置是否存在
            throw new BusinessException(ErrorCode.NOT_FOUND, "模型配置不存在");
        }
        deactivateOthers(userId, profile.getId());
        profile.setIsActive(1);
        profileMapper.updateById(profile);
        return AiProfileView.from(profile);
    }

    private void deactivateOthers(Long userId, Long keepId) {
        profileMapper.update(null, new LambdaUpdateWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId)
                .ne(AiProfile::getId, keepId)
                .set(AiProfile::getIsActive, 0));
    }
}
