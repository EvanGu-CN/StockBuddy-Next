package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.common.ApiResponse;
import com.stockbuddy.core.common.GlobalExceptionHandler;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RagControllerTest {

    private static final String PDF_BYTES = "%PDF-1.4 fake financial report body";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private com.stockbuddy.core.domain.mapper.RagDocumentMapper ragDocumentMapper;

    @Autowired
    private MultipartProperties multipartProperties;

    @Autowired
    private GlobalExceptionHandler globalExceptionHandler;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @Test
    void ingestPersistsMetadataAndDocumentIsReadableByOwner() throws Exception {
        when(aiEngineClient.ragIngest(any())).thenReturn(Map.of(
                "docUid", "ignored-by-java",
                "pageCount", 3,
                "chunks", 7));

        String token = registerAndLogin();
        MvcResult upload = mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(PDF_BYTES))
                        .param("market", "A_SHARE")
                        .param("secid", "1.600519")
                        .param("stock_name", "贵州茅台")
                        .param("title", "2024 年年度报告")
                        .param("source_type", "ANNUAL_REPORT")
                        .param("fiscal_period", "2024A")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.status").value("PARSED"))
                .andExpect(jsonPath("$.data.pageCount").value(3))
                .andReturn();

        String docUid = objectMapper.readTree(upload.getResponse().getContentAsString())
                .path("data").path("docUid").asText();

        mockMvc.perform(get("/api/v2/rag/documents/{docUid}", docUid)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.docUid").value(docUid))
                .andExpect(jsonPath("$.data.stockName").value("贵州茅台"));

        mockMvc.perform(get("/api/v2/rag/documents")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void anotherUserCannotReadSomeoneElsesDocument() throws Exception {
        when(aiEngineClient.ragIngest(any())).thenReturn(Map.of("pageCount", 1));
        String ownerToken = registerAndLogin();
        String otherToken = registerAndLogin();

        MvcResult upload = mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(PDF_BYTES))
                        .param("market", "HK_STOCK")
                        .param("secid", "116.00700")
                        .param("stock_name", "腾讯控股")
                        .param("title", "港股年报")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andReturn();

        String docUid = objectMapper.readTree(upload.getResponse().getContentAsString())
                .path("data").path("docUid").asText();

        mockMvc.perform(get("/api/v2/rag/documents/{docUid}", docUid)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void searchReturnsChunksFromAiEngine() throws Exception {
        Map<String, Object> item = new HashMap<>();
        item.put("chunk_uid", "doc-1-p1-t0");
        item.put("content", "| 项目 | 金额 |\n| --- | --- |\n| 营业收入 | 1000 |");
        item.put("score", 0.92);
        item.put("rerank_score", 0.81);
        item.put("rerank_reasons", List.of("官方披露 ANNUAL_REPORT", "时效性 FRESH"));
        item.put("channels", List.of("dense", "sparse"));
        item.put("source_type", "ANNUAL_REPORT");
        item.put("fiscal_period", "2024A");
        item.put("as_of", "2024-12-31");
        item.put("freshness", "FRESH");
        item.put("age_days", 340);
        item.put("conflict_metrics", List.of("营业收入"));
        item.put("page_no", 1);
        item.put("section_path", "第三节 管理层讨论与分析");
        item.put("is_table", true);
        item.put("market", "A_SHARE");
        item.put("secid", "1.600519");
        Map<String, Object> retrieval = Map.of(
                "channels", Map.of("dense", 3, "sparse", 2, "fused", 2, "reranked", 1),
                "freshness", Map.of("FRESH", 1),
                "conflicts", List.of(Map.of(
                        "metric", "营业收入",
                        "note", "同一指标在不同报告期取值不同，引用时必须绑定报告期",
                        "values", List.of(
                                Map.of("value", "800 亿元", "asOf", "2023-12-31", "chunkUid", "doc-0"),
                                Map.of("value", "1000 亿元", "asOf", "2024-12-31", "chunkUid", "doc-1-p1-t0")))),
                "poolSize", 2,
                "topRerankScore", 0.81,
                "avgRerankScore", 0.6);
        when(aiEngineClient.ragSearch(any())).thenReturn(Map.of("items", List.of(item), "retrieval", retrieval));

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/rag/search")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "query", "营业收入", "market", "A_SHARE", "secid", "1.600519", "topK", 8))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(1))
                .andExpect(jsonPath("$.data.items[0].chunkUid").value("doc-1-p1-t0"))
                .andExpect(jsonPath("$.data.items[0].isTable").value(true))
                .andExpect(jsonPath("$.data.items[0].market").value("A_SHARE"))
                .andExpect(jsonPath("$.data.items[0].rerankScore").value(0.81))
                .andExpect(jsonPath("$.data.items[0].freshness").value("FRESH"))
                .andExpect(jsonPath("$.data.items[0].sourceType").value("ANNUAL_REPORT"))
                .andExpect(jsonPath("$.data.items[0].conflictMetrics[0]").value("营业收入"))
                .andExpect(jsonPath("$.data.retrieval.channels.reranked").value(1))
                .andExpect(jsonPath("$.data.retrieval.conflicts[0].metric").value("营业收入"))
                .andExpect(jsonPath("$.data.retrieval.topRerankScore").value(0.81));

        assertThat(meterRegistry.get("stockbuddy_rag_recall_total")
                .tag("channel", "dense").counter().count()).isGreaterThanOrEqualTo(3.0);
        assertThat(meterRegistry.get("stockbuddy_rag_freshness_total")
                .tag("state", "FRESH").counter().count()).isGreaterThanOrEqualTo(1.0);
        assertThat(meterRegistry.get("stockbuddy_rag_rerank_score")
                .tag("kind", "top").summary().count()).isGreaterThanOrEqualTo(1L);
        assertThat(meterRegistry.get("stockbuddy_rag_conflict_total").counter().count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void invalidMarketAndSecidPairIsRejected() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(PDF_BYTES))
                        .param("market", "A_SHARE")
                        .param("secid", "116.00700")
                        .param("stock_name", "错误组合")
                        .param("title", "非法实体")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void unauthenticatedIngestReturns401() throws Exception {
        mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(PDF_BYTES))
                        .param("market", "A_SHARE")
                        .param("secid", "1.600519")
                        .param("stock_name", "贵州茅台")
                        .param("title", "未登录"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void multipartLimitsSupport20MbAndMaxUploadReturns413() {
        assertThat(multipartProperties.getMaxFileSize().toMegabytes()).isGreaterThanOrEqualTo(20L);
        assertThat(multipartProperties.getMaxRequestSize().toMegabytes()).isGreaterThanOrEqualTo(25L);

        ResponseEntity<ApiResponse<Void>> response = globalExceptionHandler.handleMaxUploadSize(
                new MaxUploadSizeExceededException(20L * 1024 * 1024));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(response.getBody().message()).isEqualTo("单文件不得超过 20MB");
    }

    @Test
    void failedUploadCanBeRetriedWithSamePdf() throws Exception {
        when(aiEngineClient.ragIngest(any()))
                .thenThrow(new RuntimeException("temporary failure"))
                .thenReturn(Map.of("pageCount", 12, "chunks", 24));

        String token = registerAndLogin();
        String uniquePdf = "%PDF-1.4 retry-body-" + UUID.randomUUID();

        mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(uniquePdf))
                        .param("market", "A_SHARE")
                        .param("secid", "1.600519")
                        .param("stock_name", "贵州茅台")
                        .param("title", "重试年报")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("UPSTREAM_ERROR"));

        mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(uniquePdf))
                        .param("market", "A_SHARE")
                        .param("secid", "1.600519")
                        .param("stock_name", "贵州茅台")
                        .param("title", "重试年报")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PARSED"))
                .andExpect(jsonPath("$.data.pageCount").value(12));
    }

    @Test
    void upstream400DetailMapsToValidationError() throws Exception {
        byte[] body = "{\"detail\":\"PDF 解析失败或无可提取内容\"}".getBytes(StandardCharsets.UTF_8);
        when(aiEngineClient.ragIngest(any()))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY, body, StandardCharsets.UTF_8));

        String token = registerAndLogin();
        String uniquePdf = "%PDF-1.4 unreadable-" + UUID.randomUUID();

        mockMvc.perform(multipart("/api/v2/rag/documents")
                        .file(pdfFile(uniquePdf))
                        .param("market", "A_SHARE")
                        .param("secid", "1.600519")
                        .param("stock_name", "贵州茅台")
                        .param("title", "扫描件")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("PDF 解析失败或无可提取内容"));
    }

    @Test
    void syncFilingsForwardsToAiEngineAndValidatesAuthAndScope() throws Exception {
        mockMvc.perform(post("/api/v2/rag/sync-filings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "market", "A_SHARE", "secid", "0.300750", "stockName", "宁德时代"))))
                .andExpect(status().isUnauthorized());

        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/rag/sync-filings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "market", "A_SHARE", "secid", "116.03750", "stockName", "错配"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        Map<String, Object> syncPayload = new HashMap<>();
        syncPayload.put("market", "A_SHARE");
        syncPayload.put("secid", "0.300750");
        syncPayload.put("stockName", "宁德时代");
        syncPayload.put("totalAvailable", 2);
        syncPayload.put("ingestedCount", 1);
        syncPayload.put("skippedCount", 1);
        syncPayload.put("failedCount", 0);
        syncPayload.put("elapsedMs", 850);
        syncPayload.put("synced", List.of(Map.of(
                "docUid", "pub-123", "title", "2026年三季度报告",
                "sourceType", "QUARTERLY_REPORT", "fiscalPeriod", "2026Q3",
                "pageCount", 13, "chunkCount", 24)));
        syncPayload.put("skipped", List.of());
        syncPayload.put("failed", List.of());
        when(aiEngineClient.ragSyncFilings(any())).thenReturn(syncPayload);

        mockMvc.perform(post("/api/v2/rag/sync-filings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "market", "A_SHARE", "secid", "0.300750", "stockName", "宁德时代", "maxDocs", 2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ingestedCount").value(1))
                .andExpect(jsonPath("$.data.skippedCount").value(1))
                .andExpect(jsonPath("$.data.synced[0].docUid").value("pub-123"));
    }

    @Test
    void sharedOfficialDocumentIsVisibleToAllUsersWhilePrivateDocsRemainIsolated() throws Exception {
        String userA = registerAndLogin();
        String userB = registerAndLogin();

        String sharedUid = "pub-shared-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        com.stockbuddy.core.domain.entity.RagDocument sharedDoc = new com.stockbuddy.core.domain.entity.RagDocument();
        sharedDoc.setDocUid(sharedUid);
        sharedDoc.setUserId(null);
        sharedDoc.setMarket("A_SHARE");
        sharedDoc.setSecid("0.300750");
        sharedDoc.setStockName("宁德时代");
        sharedDoc.setFiscalPeriod("2026Q3");
        sharedDoc.setSourceType("QUARTERLY_REPORT");
        sharedDoc.setTitle("2026年三季度报告");
        sharedDoc.setStatus("PARSED");
        sharedDoc.setPageCount(13);
        ragDocumentMapper.insert(sharedDoc);
        try {
            mockMvc.perform(get("/api/v2/rag/documents/{docUid}", sharedUid)
                            .header("Authorization", "Bearer " + userA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.shared").value(true));

            mockMvc.perform(get("/api/v2/rag/documents/{docUid}", sharedUid)
                            .header("Authorization", "Bearer " + userB))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.shared").value(true));

            mockMvc.perform(get("/api/v2/rag/documents")
                            .header("Authorization", "Bearer " + userB))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.docUid == '" + sharedUid + "')].shared").value(true));
        } finally {
            ragDocumentMapper.deleteById(sharedDoc.getId());
        }
    }

    private MockMultipartFile pdfFile(String content) {
        return new MockMultipartFile("file", "report.pdf", "application/pdf",
                content.getBytes(StandardCharsets.UTF_8));
    }

    private String registerAndLogin() throws Exception {
        String username = "rag_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        return node.path("data").path("token").asText();
    }
}
