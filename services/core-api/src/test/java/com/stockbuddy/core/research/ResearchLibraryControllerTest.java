package com.stockbuddy.core.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.UserMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * J-01 research library: immutable revisions, Markdown download, logical delete, the
 * read-only VALUATION union and cross-user isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ResearchLibraryControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AiValuationMapper valuationMapper;

    @Autowired
    private UserMapper userMapper;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/research/reports")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v2/research/reports")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void importedReportGetsRevisionOneAndNewRevisionsNeverOverwriteOldOnes() throws Exception {
        String token = registerAndLogin();

        MvcResult created = mockMvc.perform(post("/api/v2/research/reports")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "中国平安 2026 复盘",
                                "summary", "手工导入",
                                "market", "A_SHARE",
                                "secid", "1.601318",
                                "contentMd", "# 第一版\n\n买入逻辑"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceType").value("IMPORT"))
                .andExpect(jsonPath("$.data.currentRevisionNo").value(1))
                .andExpect(jsonPath("$.data.revisions.length()").value(1))
                .andReturn();
        long reportId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mockMvc.perform(post("/api/v2/research/reports/" + reportId + "/revisions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "contentMd", "# 第二版\n\n补充估值区间",
                                "modelName", "manual"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentRevisionNo").value(2))
                .andExpect(jsonPath("$.data.contentMd").value("# 第二版\n\n补充估值区间"));

        MvcResult revisions = mockMvc.perform(get("/api/v2/research/reports/" + reportId + "/revisions")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andReturn();
        JsonNode rows = objectMapper.readTree(revisions.getResponse().getContentAsString()).path("data");
        assertThat(rows.get(0).path("revisionNo").asInt()).isEqualTo(1);
        assertThat(rows.get(0).path("contentMd").asText()).isEqualTo("# 第一版\n\n买入逻辑");
        assertThat(rows.get(1).path("revisionNo").asInt()).isEqualTo(2);
        // immutable history: different fingerprints, nothing rewritten
        assertThat(rows.get(0).path("contentHash").asText())
                .isNotEqualTo(rows.get(1).path("contentHash").asText());

        MvcResult download = mockMvc.perform(get("/api/v2/research/reports/" + reportId + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(download.getResponse().getContentAsString()).contains("# 第二版");
        assertThat(download.getResponse().getHeader("Content-Disposition")).contains("rev2.md");

        // logical delete removes it from the library without touching history
        mockMvc.perform(delete("/api/v2/research/reports/" + reportId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v2/research/reports/" + reportId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/research/reports")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void valuationReportsAreAReadOnlyUnionAndFilterableBySourceType() throws Exception {
        String token = registerAndLogin();
        Long userId = userIdOfToken(token);
        seedValuation(userId);

        mockMvc.perform(get("/api/v2/research/reports")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].sourceType").value("VALUATION"))
                .andExpect(jsonPath("$.data[0].readOnly").value(true))
                .andExpect(jsonPath("$.data[0].id").value("V:" + valuationId(userId)))
                .andExpect(jsonPath("$.data[0].reportId").doesNotExist())
                .andExpect(jsonPath("$.data[0].valuationId").value(valuationId(userId)));

        mockMvc.perform(get("/api/v2/research/reports?sourceType=IMPORT")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(0));

        mockMvc.perform(post("/api/v2/research/reports")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "非法来源",
                                "market", "A_SHARE",
                                "secid", "1.601318",
                                "sourceType", "VALUATION",
                                "contentMd", "# x"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void valuationDetailAndDownloadRenderTheStoredReadOnlyRow() throws Exception {
        String token = registerAndLogin();
        Long userId = userIdOfToken(token);
        seedValuation(userId);
        long valuationId = valuationId(userId);

        mockMvc.perform(get("/api/v2/research/reports/valuation/" + valuationId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(valuationId))
                .andExpect(jsonPath("$.data.market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.secid").value("1.601318"))
                .andExpect(jsonPath("$.data.weightedValue").value(58.32))
                .andExpect(jsonPath("$.data.uncertainty").value("LOW"))
                .andExpect(jsonPath("$.data.structureStatus").value("OK"))
                .andExpect(jsonPath("$.data.fullReportMd").value("# 估值报告\n\nStage 1 纪要"))
                .andExpect(jsonPath("$.data.valuationMode").value("COMPREHENSIVE"))
                .andExpect(jsonPath("$.data.engineVersion").value("v2.0.0"))
                .andExpect(jsonPath("$.data.referenceBuy").isArray())
                .andExpect(jsonPath("$.data.referenceSell").isArray());

        MvcResult download = mockMvc.perform(get("/api/v2/research/reports/valuation/" + valuationId + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        String markdown = download.getResponse().getContentAsString();
        assertThat(download.getResponse().getHeader("Content-Disposition")).contains("valuation-" + valuationId + ".md");
        // download 与详情同源：同一份加权现值、三情景、引用与 Stage 1 纪要
        assertThat(markdown).contains("# 中国平安 AI 估值报告");
        assertThat(markdown).contains("CNY 58.320");
        assertThat(markdown).contains("| bear | 46.9 | 25 | 悲观假设 |");
        assertThat(markdown).contains("| bull | 74.88 | 25 | 乐观假设 |");
        assertThat(markdown).contains("## 证据引用（2 条）");
        // P1-06：下载口径与页面一致，内部 chunk_uid 与英文枚举不得出现在导出文件
        assertThat(markdown).doesNotContain("chunk_uid");
        assertThat(markdown).doesNotContain("rag-1");
        assertThat(markdown).doesNotContain("FUNDAMENTALS");
        assertThat(markdown).contains("https://example.com/notice");
        assertThat(markdown).contains("归因：候选 12 条，返回 2 条");
        assertThat(markdown).contains("## Stage 1 纪要（原文）");
        assertThat(markdown).contains("Stage 1 纪要");

        // 只读：成果库不提供估值行的追加版本与删除（写路由根本不存在）
        mockMvc.perform(post("/api/v2/research/reports/valuation/" + valuationId + "/revisions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("contentMd", "# 改写"))))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/research/reports/valuation/" + valuationId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isMethodNotAllowed());
        // 只读视图未被写操作污染：详情仍然是同一份数据
        mockMvc.perform(get("/api/v2/research/reports/valuation/" + valuationId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fullReportMd").value("# 估值报告\n\nStage 1 纪要"));
    }

    @Test
    void crossUserValuationAccessIsNotFound() throws Exception {
        String owner = registerAndLogin();
        seedValuation(userIdOfToken(owner));
        long valuationId = valuationId(userIdOfToken(owner));

        String other = registerAndLogin();
        mockMvc.perform(get("/api/v2/research/reports/valuation/" + valuationId)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/research/reports/valuation/" + valuationId + "/download")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/research/reports/valuation/" + valuationId))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void crossUserAccessIsNotFound() throws Exception {
        String owner = registerAndLogin();
        MvcResult created = mockMvc.perform(post("/api/v2/research/reports")
                        .header("Authorization", "Bearer " + owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "私有报告",
                                "market", "HK_STOCK",
                                "secid", "116.00700",
                                "contentMd", "# 私有"))))
                .andExpect(status().isOk())
                .andReturn();
        long reportId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        String other = registerAndLogin();
        mockMvc.perform(get("/api/v2/research/reports/" + reportId)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/research/reports/" + reportId + "/revisions")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v2/research/reports/" + reportId + "/download")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v2/research/reports/" + reportId)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ helpers

    private Long userIdOfToken(String token) throws Exception {
        MvcResult me = mockMvc.perform(get("/api/v2/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(me.getResponse().getContentAsString()).path("data").path("id").asLong();
    }

    private void seedValuation(Long userId) {
        AiValuation valuation = new AiValuation();
        valuation.setUserId(userId);
        valuation.setBatchId("b-" + UUID.randomUUID());
        valuation.setMarket("A_SHARE");
        valuation.setSecid("1.601318");
        valuation.setStockName("中国平安");
        valuation.setCurrency("CNY");
        valuation.setEngineVersion("v2.0.0");
        valuation.setDataAsOf(LocalDate.now());
        valuation.setWeightedValue(new BigDecimal("58.320"));
        valuation.setUncertainty("LOW");
        valuation.setScenariosJson("[{\"name\":\"bear\",\"value\":46.9,\"probability\":25,\"rationale\":\"悲观假设\"},"
                + "{\"name\":\"base\",\"value\":55.5,\"probability\":50,\"rationale\":\"中性假设\"},"
                + "{\"name\":\"bull\",\"value\":74.88,\"probability\":25,\"rationale\":\"乐观假设\"}]");
        valuation.setCitationsJson("{\"items\":[{\"chunk_uid\":\"rag-1\",\"source_type\":\"ANNOUNCEMENT\","
                + "\"trust_level\":\"FILED\",\"title\":\"三季度报告\",\"url\":\"https://example.com/notice\","
                + "\"as_of\":\"2026-10-30\",\"note\":\"利润增长\",\"cited\":true},"
                + "{\"chunk_uid\":\"web-2\",\"source_type\":\"EXTERNAL_WEB\",\"trust_level\":\"EXTERNAL\","
                + "\"title\":\"行业观察\",\"url\":null,\"as_of\":null,\"note\":\"\",\"cited\":false}],"
                + "\"report\":{\"total\":2,\"candidates\":12,\"errors\":[],\"skipped\":[],\"degraded\":false,"
                + "\"elapsedMs\":120}}");
        valuation.setFullReportMd("# 估值报告\n\nStage 1 纪要");
        valuation.setSanitizedHtml("<h1>估值报告</h1>");
        valuation.setStructureStatus("OK");
        valuation.setValuationMode("COMPREHENSIVE");
        valuation.setCreatedAt(LocalDateTime.now());
        valuationMapper.insert(valuation);
    }

    private long valuationId(Long userId) {
        AiValuation latest = valuationMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AiValuation>()
                        .eq(AiValuation::getUserId, userId)
                        .orderByDesc(AiValuation::getId)
                        .last("LIMIT 1"));
        assertThat(latest).isNotNull();
        return latest.getId();
    }

    private String registerAndLogin() throws Exception {
        String username = "lib_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", "secret123"))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }
}
