package com.stockbuddy.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.BusinessException;
import com.stockbuddy.core.common.ErrorCode;
import com.stockbuddy.core.controller.dto.ConnectivityTestView;
import com.stockbuddy.core.controller.dto.SearchProfileRequest;
import com.stockbuddy.core.controller.dto.SearchProfileUpdateRequest;
import com.stockbuddy.core.controller.dto.SearchProfileView;
import com.stockbuddy.core.domain.entity.SearchProfile;
import com.stockbuddy.core.domain.mapper.SearchProfileMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Manages per-user web search API profiles (TAVILY / BOCHA / SERPER / BRAVE).
 *
 * <p>Plaintext keys are encrypted via {@code ai-engine /internal/v1/crypto/seal-key};
 * Java and frontend callers only ever receive masked key hints.
 */
@Service
public class SearchProfileService {

    private static final Map<String, String> DEFAULT_ENDPOINTS = Map.ofEntries(
            Map.entry("DEEPSEEK", "https://api.deepseek.com/v1/tools/search"),
            Map.entry("BAIDU", "https://qianfan.baidubce.com/v2/ai_search/web_search"),
            Map.entry("ZHIPU", "https://open.bigmodel.cn/api/paas/v4/web_search"),
            Map.entry("ALIYUN_IQS", "https://cloud-iqs.aliyuncs.com/search/unified"),
            Map.entry("BOCHA", "https://api.bochaai.com/v1/web-search"),
            Map.entry("METASO", "https://metaso.cn/api/v1/search"),
            Map.entry("TAVILY", "https://api.tavily.com/search"),
            Map.entry("SERPER", "https://google.serper.dev/search"),
            Map.entry("BRAVE", "https://api.search.brave.com/res/v1/web/search")
    );

    private static final Set<String> TAVILY_TOPICS = Set.of("finance", "general", "news");
    private static final Set<String> ZHIPU_ENGINES = Set.of(
            "search_pro", "search_std", "search_pro_sogou", "search_pro_quark"
    );
    private static final Map<String, String> ALIYUN_IQS_ENGINES = Map.of(
            "cnauto", "CNAuto",
            "cnlitebasic", "CNLiteBasic",
            "generic", "Generic",
            "genericadvanced", "GenericAdvanced"
    );

    private final SearchProfileMapper profileMapper;
    private final AiEngineClient aiEngineClient;

    public SearchProfileService(SearchProfileMapper profileMapper, AiEngineClient aiEngineClient) {
        this.profileMapper = profileMapper;
        this.aiEngineClient = aiEngineClient;
    }

    public List<SearchProfileView> list(Long userId) {
        List<SearchProfile> profiles = profileMapper.selectList(new LambdaQueryWrapper<SearchProfile>()
                .eq(SearchProfile::getOwnerUserId, userId)
                .orderByAsc(SearchProfile::getProviderName));
        SearchProfile effective = findEffective(profiles);
        return profiles.stream()
                .map(p -> SearchProfileView.from(p, effective != null && p.getId().equals(effective.getId())))
                .toList();
    }

    @Transactional
    public SearchProfileView save(Long userId, SearchProfileRequest request) {
        String providerName = normalizeRequired(request.providerName(), 64, "配置名称");
        String providerType = normalizeProviderType(request.providerType());
        String apiBase = normalizeApiBase(request.apiBase(), providerType);
        String searchTopic = normalizeTopic(request.searchTopic(), providerType);
        SealedSecret sealed = sealKey(request.apiKey(), providerType);

        SearchProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<SearchProfile>()
                .eq(SearchProfile::getOwnerUserId, userId)
                .eq(SearchProfile::getProviderName, providerName)
                .last("LIMIT 1"));
        boolean insert = profile == null;
        if (insert) {
            profile = new SearchProfile();
            profile.setOwnerUserId(userId);
            profile.setProviderName(providerName);
        }
        profile.setProviderType(providerType);
        profile.setApiBase(apiBase);
        profile.setSearchTopic(searchTopic);
        profile.setApiKeyCiphertext(sealed.ciphertext());
        profile.setKeyHint(sealed.keyHint());
        profile.setIsActive(1);
        profile.setUpdatedAt(LocalDateTime.now());
        if (insert) {
            profileMapper.insert(profile);
        } else {
            profileMapper.updateById(profile);
        }
        deactivateOthers(userId, profile.getId());
        return SearchProfileView.from(profile);
    }

    @Transactional
    public SearchProfileView update(Long userId, Long id, SearchProfileUpdateRequest request) {
        SearchProfile profile = requireOwned(userId, id);
        String providerName = normalizeRequired(request.providerName(), 64, "配置名称");
        String providerType = normalizeProviderType(request.providerType());
        String apiBase = normalizeApiBase(request.apiBase(), providerType);
        String searchTopic = normalizeTopic(request.searchTopic(), providerType);

        if (!providerName.equals(profile.getProviderName())) {
            SearchProfile conflict = profileMapper.selectOne(new LambdaQueryWrapper<SearchProfile>()
                    .eq(SearchProfile::getOwnerUserId, userId)
                    .eq(SearchProfile::getProviderName, providerName)
                    .ne(SearchProfile::getId, id)
                    .last("LIMIT 1"));
            if (conflict != null) {
                throw new BusinessException(ErrorCode.CONFLICT, "同名搜索配置已存在");
            }
        }

        if (request.apiKey() != null && !request.apiKey().isBlank()) {
            SealedSecret sealed = sealKey(request.apiKey(), providerType);
            profile.setApiKeyCiphertext(sealed.ciphertext());
            profile.setKeyHint(sealed.keyHint());
        }

        profile.setProviderName(providerName);
        profile.setProviderType(providerType);
        profile.setApiBase(apiBase);
        profile.setSearchTopic(searchTopic);
        profile.setUpdatedAt(LocalDateTime.now());
        profileMapper.updateById(profile);

        List<SearchProfile> profiles = profileMapper.selectList(new LambdaQueryWrapper<SearchProfile>()
                .eq(SearchProfile::getOwnerUserId, userId));
        SearchProfile effective = findEffective(profiles);
        return SearchProfileView.from(profile, effective != null && profile.getId().equals(effective.getId()));
    }

    @Transactional
    public SearchProfileView activate(Long userId, Long id) {
        SearchProfile profile = requireOwned(userId, id);
        deactivateOthers(userId, profile.getId());
        profile.setIsActive(1);
        profile.setUpdatedAt(LocalDateTime.now());
        profileMapper.updateById(profile);
        return SearchProfileView.from(profile);
    }

    @Transactional
    public SearchProfileView deactivate(Long userId, Long id) {
        SearchProfile profile = requireOwned(userId, id);
        profile.setIsActive(0);
        profile.setUpdatedAt(LocalDateTime.now());
        profileMapper.updateById(profile);
        return SearchProfileView.from(profile, false);
    }

    @Transactional
    public void delete(Long userId, Long id) {
        requireOwned(userId, id);
        profileMapper.delete(new LambdaQueryWrapper<SearchProfile>()
                .eq(SearchProfile::getId, id)
                .eq(SearchProfile::getOwnerUserId, userId));
    }

    /** Test connectivity using only ciphertext forwarded to ai-engine; plaintext key never leaves Python. */
    public ConnectivityTestView test(Long userId, Long id) {
        SearchProfile profile = requireOwned(userId, id);
        return runSearchTest(profile.getProviderType(), profile.getApiBase(),
                profile.getSearchTopic(), profile.getApiKeyCiphertext());
    }

    /**
     * 未保存表单的即时连通性测试：先用 ai-engine 密封当前密钥，再复用同一探测端点；
     * 不落库、不返回明文 Key。
     */
    public ConnectivityTestView testDraft(Long userId, SearchProfileRequest request) {
        normalizeRequired(request.providerName(), 64, "配置名称");
        String providerType = normalizeProviderType(request.providerType());
        String apiBase = normalizeApiBase(request.apiBase(), providerType);
        String searchTopic = normalizeTopic(request.searchTopic(), providerType);
        String rawKey = normalizeRequired(request.apiKey(), 512, "API Key");
        SealedSecret sealed;
        try {
            sealed = sealKey(rawKey, providerType);
        } catch (RuntimeException ex) {
            return new ConnectivityTestView(false, 0L, "密钥加密服务不可用，请稍后重试", 0, null);
        }
        return runSearchTest(providerType, apiBase, searchTopic, sealed.ciphertext());
    }

    private ConnectivityTestView runSearchTest(String providerType, String apiBase,
                                               String searchTopic, String ciphertext) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("provider_type", providerType);
        payload.put("api_base", apiBase);
        payload.put("search_topic", searchTopic);
        payload.put("api_key_ciphertext", ciphertext);
        Map<String, Object> result;
        try {
            result = aiEngineClient.testSearchProfile(payload);
        } catch (RuntimeException ex) {
            return new ConnectivityTestView(false, 0L, "计算服务不可用：" + ex.getMessage(), 0, null);
        }
        boolean ok = Boolean.TRUE.equals(result != null ? result.get("ok") : null);
        long latencyMs = result != null && result.get("latencyMs") instanceof Number n ? n.longValue() : 0L;
        int hits = result != null && result.get("hits") instanceof Number n ? n.intValue() : 0;
        String message = result != null && result.get("message") != null ? String.valueOf(result.get("message")) : (ok ? "连接成功" : "连接失败");
        return new ConnectivityTestView(ok, latencyMs, message, hits, null);
    }

    private SearchProfile requireOwned(Long userId, Long id) {
        SearchProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<SearchProfile>()
                .eq(SearchProfile::getId, id)
                .eq(SearchProfile::getOwnerUserId, userId)
                .last("LIMIT 1"));
        if (profile == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "搜索配置不存在");
        }
        return profile;
    }

    private SearchProfile findEffective(List<SearchProfile> profiles) {
        return profiles.stream()
                .filter(p -> p.getIsActive() != null && p.getIsActive() == 1)
                .max(Comparator
                        .comparing((SearchProfile p) -> p.getUpdatedAt() == null ? LocalDateTime.MIN : p.getUpdatedAt())
                        .thenComparing(SearchProfile::getId))
                .orElse(null);
    }

    private SealedSecret sealKey(String rawKey, String providerType) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("api_key", rawKey.trim());
        payload.put("provider", "search:" + providerType);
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

    private String normalizeProviderType(String raw) {
        String normalized = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!DEFAULT_ENDPOINTS.containsKey(normalized)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "不支持的搜索服务类型，可选：DEEPSEEK / BAIDU / ZHIPU / ALIYUN_IQS / BOCHA / METASO / TAVILY / SERPER / BRAVE");
        }
        return normalized;
    }

    private String normalizeApiBase(String raw, String providerType) {
        String candidate = raw == null || raw.isBlank() ? DEFAULT_ENDPOINTS.get(providerType) : raw.trim();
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

    private String normalizeTopic(String raw, String providerType) {
        String trimmed = raw == null ? "" : raw.trim();
        if ("TAVILY".equals(providerType)) {
            String topic = trimmed.isEmpty() ? "finance" : trimmed.toLowerCase(Locale.ROOT);
            if (!TAVILY_TOPICS.contains(topic)) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "Tavily 搜索主题仅支持 finance / general / news");
            }
            return topic;
        }
        if ("ZHIPU".equals(providerType)) {
            String engine = trimmed.isEmpty() ? "search_pro" : trimmed.toLowerCase(Locale.ROOT);
            if (!ZHIPU_ENGINES.contains(engine)) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "智谱搜索引擎仅支持 search_pro / search_std / search_pro_sogou / search_pro_quark");
            }
            return engine;
        }
        if ("ALIYUN_IQS".equals(providerType)) {
            String key = trimmed.isEmpty() ? "cnauto" : trimmed.toLowerCase(Locale.ROOT);
            String canonical = ALIYUN_IQS_ENGINES.get(key);
            if (canonical == null) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "阿里云 IQS 引擎仅支持 CNAuto / CNLiteBasic / Generic / GenericAdvanced");
            }
            return canonical;
        }
        return null;
    }

    private void deactivateOthers(Long userId, Long keepId) {
        profileMapper.update(null, new LambdaUpdateWrapper<SearchProfile>()
                .eq(SearchProfile::getOwnerUserId, userId)
                .ne(SearchProfile::getId, keepId)
                .set(SearchProfile::getIsActive, 0));
    }

    private record SealedSecret(String ciphertext, String keyHint) {
    }
}
