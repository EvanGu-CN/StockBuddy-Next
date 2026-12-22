package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.AiProfileRequest;
import com.stockbuddy.core.controller.dto.AiProfileUpdateRequest;
import com.stockbuddy.core.controller.dto.AiProfileView;
import com.stockbuddy.core.controller.dto.ConnectivityTestView;
import com.stockbuddy.core.domain.entity.AiProfile;
import com.stockbuddy.core.domain.mapper.AiProfileMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stores only the Fernet ciphertext returned by the ai-engine plus a masked key hint.
 *
 * <p>Exactly one profile per user is {@code is_active=1}: saving a profile activates it and
 * deactivates the others, so the model the user just configured is the one BYOK tasks use.
 */
@Service
public class AiProfileService {

    private static final String DEFAULT_API_BASE = "https://api.deepseek.com/v1";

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
        AiProfile effective = findEffective(profiles);
        return profiles.stream()
                .map(p -> AiProfileView.from(p, effective != null && p.getId().equals(effective.getId())))
                .toList();
    }

    @Transactional
    public AiProfileView save(Long userId, AiProfileRequest request) {
        String providerName = normalizeRequired(request.providerName(), 64, "模型服务商");
        String modelName = normalizeRequired(request.modelName(), 120, "模型名称");
        String apiBase = normalizeApiBase(request.apiBase());
        SealedSecret sealed = sealKey(request.apiKey(), providerName);

        AiProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId)
                .eq(AiProfile::getProviderName, providerName)
                .last("LIMIT 1"));
        boolean insert = profile == null;
        if (insert) {
            profile = new AiProfile();
            profile.setOwnerUserId(userId);
            profile.setProviderName(providerName);
        }
        profile.setApiBase(apiBase);
        profile.setModelName(modelName);
        profile.setApiKeyCiphertext(sealed.ciphertext());
        profile.setKeyHint(sealed.keyHint());
        profile.setThinkingEnabled(Boolean.FALSE.equals(request.thinkingEnabled()) ? 0 : 1);
        profile.setWebSearchEnabled(Boolean.FALSE.equals(request.webSearchEnabled()) ? 0 : 1);
        profile.setIsActive(1);
        profile.setUpdatedAt(LocalDateTime.now());
        if (insert) {
            profileMapper.insert(profile);
        } else {
            profileMapper.updateById(profile);
        }
        // 保存即启用：停用该用户的其他配置，保证 BYOK 任务只会命中刚保存的这份
        deactivateOthers(userId, profile.getId());
        return AiProfileView.from(profile);
    }

    /** Update an existing profile; rotates the encrypted key only when a new apiKey is supplied. */
    @Transactional
    public AiProfileView update(Long userId, Long id, AiProfileUpdateRequest request) {
        AiProfile profile = requireOwned(userId, id);
        String providerName = normalizeRequired(request.providerName(), 64, "模型服务商");
        String modelName = normalizeRequired(request.modelName(), 120, "模型名称");
        String apiBase = normalizeApiBase(request.apiBase());

        if (!providerName.equals(profile.getProviderName())) {
            AiProfile conflict = profileMapper.selectOne(new LambdaQueryWrapper<AiProfile>()
                    .eq(AiProfile::getOwnerUserId, userId)
                    .eq(AiProfile::getProviderName, providerName)
                    .ne(AiProfile::getId, id)
                    .last("LIMIT 1"));
            if (conflict != null) {
                throw new BusinessException(ErrorCode.CONFLICT, "同名模型服务商配置已存在");
            }
        }

        if (request.apiKey() != null && !request.apiKey().isBlank()) {
            SealedSecret sealed = sealKey(request.apiKey(), providerName);
            profile.setApiKeyCiphertext(sealed.ciphertext());
            profile.setKeyHint(sealed.keyHint());
        }

        profile.setProviderName(providerName);
        profile.setApiBase(apiBase);
        profile.setModelName(modelName);
        profile.setThinkingEnabled(Boolean.FALSE.equals(request.thinkingEnabled()) ? 0 : 1);
        profile.setWebSearchEnabled(Boolean.FALSE.equals(request.webSearchEnabled()) ? 0 : 1);
        profile.setUpdatedAt(LocalDateTime.now());
        profileMapper.updateById(profile);

        List<AiProfile> profiles = profileMapper.selectList(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId));
        AiProfile effective = findEffective(profiles);
        return AiProfileView.from(profile, effective != null && profile.getId().equals(effective.getId()));
    }

    /** Delete one user-owned profile without auto-activating other saved profiles. */
    @Transactional
    public void delete(Long userId, Long id) {
        requireOwned(userId, id);
        profileMapper.delete(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getId, id)
                .eq(AiProfile::getOwnerUserId, userId));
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
        profile.setUpdatedAt(LocalDateTime.now());
        profileMapper.updateById(profile);
        return AiProfileView.from(profile);
    }

    /** Test connectivity using only ciphertext forwarded to ai-engine; plaintext key never leaves Python. */
    public ConnectivityTestView test(Long userId, Long id) {
        AiProfile profile = requireOwned(userId, id);
        return runLlmTest(profile.getApiBase(), profile.getModelName(), profile.getApiKeyCiphertext());
    }

    /**
     * 未保存表单的即时连通性测试：先用 ai-engine 密封当前密钥，再复用同一探测端点；
     * 不落库、不返回明文 Key，响应与日志仅含脱敏结果。
     */
    public ConnectivityTestView testDraft(Long userId, AiProfileRequest request) {
        String providerName = normalizeRequired(request.providerName(), 64, "模型服务商");
        String modelName = normalizeRequired(request.modelName(), 120, "模型名称");
        String apiBase = normalizeApiBase(request.apiBase());
        String rawKey = normalizeRequired(request.apiKey(), 512, "API Key");
        SealedSecret sealed;
        try {
            sealed = sealKey(rawKey, providerName);
        } catch (RuntimeException ex) {
            return new ConnectivityTestView(false, 0L, "密钥加密服务不可用，请稍后重试", null, modelName);
        }
        return runLlmTest(apiBase, modelName, sealed.ciphertext());
    }

    private ConnectivityTestView runLlmTest(String apiBase, String modelName, String ciphertext) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("api_base", apiBase);
        payload.put("model_name", modelName);
        payload.put("api_key_ciphertext", ciphertext);
        Map<String, Object> result;
        try {
            result = aiEngineClient.testLlmProfile(payload);
        } catch (RuntimeException ex) {
            return new ConnectivityTestView(false, 0L, "计算服务不可用：" + ex.getMessage(), null, modelName);
        }
        boolean ok = Boolean.TRUE.equals(result != null ? result.get("ok") : null);
        long latencyMs = result != null && result.get("latencyMs") instanceof Number n ? n.longValue() : 0L;
        String message = result != null && result.get("message") != null ? String.valueOf(result.get("message")) : (ok ? "连接成功" : "连接失败");
        String model = result != null && result.get("model") != null ? String.valueOf(result.get("model")) : modelName;
        return new ConnectivityTestView(ok, latencyMs, message, null, model);
    }

    private AiProfile requireOwned(Long userId, Long id) {
        AiProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<AiProfile>()
                .eq(AiProfile::getId, id)
                .eq(AiProfile::getOwnerUserId, userId)
                .last("LIMIT 1"));
        if (profile == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "模型配置不存在");
        }
        return profile;
    }

    private AiProfile findEffective(List<AiProfile> profiles) {
        return profiles.stream()
                .filter(p -> p.getIsActive() != null && p.getIsActive() == 1)
                .max(Comparator
                        .comparing((AiProfile p) -> p.getUpdatedAt() == null ? LocalDateTime.MIN : p.getUpdatedAt())
                        .thenComparing(AiProfile::getId))
                .orElse(null);
    }

    private SealedSecret sealKey(String rawKey, String providerName) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("api_key", rawKey.trim());
        payload.put("provider", providerName);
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
        return new SealedSecret(String.valueOf(ciphertext), keyHint);
    }

    private String normalizeRequired(String value, int maxLen, String label) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "不能为空");
        }
        if (trimmed.length() > maxLen) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, label + "长度不能超过 " + maxLen + " 字符");
        }
        return trimmed;
    }

    private String normalizeApiBase(String raw) {
        String candidate = raw == null || raw.isBlank() ? DEFAULT_API_BASE : raw.trim();
        if (candidate.length() > 255) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "接口地址长度不能超过 255 字符");
        }
        URI uri;
        try {
            uri = URI.create(candidate);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "接口地址格式不合法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!"http".equals(scheme) && !"https".equals(scheme))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "接口地址必须是合法的 http/https URL");
        }
        return candidate;
    }

    private void deactivateOthers(Long userId, Long keepId) {
        profileMapper.update(null, new LambdaUpdateWrapper<AiProfile>()
                .eq(AiProfile::getOwnerUserId, userId)
                .ne(AiProfile::getId, keepId)
                .set(AiProfile::getIsActive, 0));
    }

    private record SealedSecret(String ciphertext, String keyHint) {
    }
}
