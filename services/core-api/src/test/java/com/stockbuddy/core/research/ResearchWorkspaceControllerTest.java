package com.stockbuddy.core.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.domain.entity.ResearchReport;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.mapper.ResearchReportMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ResearchWorkspaceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StockMapper stockMapper;

    @Autowired
    private ResearchReportMapper reportMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void clearState() {
        reset(aiEngineClient);
        Set<String> keys = redisTemplate.keys("sb2:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/research/watchlist-news"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v2/research/discovery"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anEmptyWatchlistExplainsWhyTheFeedIsEmpty() throws Exception {
        Session session = register();

        mockMvc.perform(get("/api/v2/research/watchlist-news").header("Authorization", session.header()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.note").value("自选为空：先加入自选股，才能汇聚其公告与新闻。"));
    }

    @Test
    void feedKeepsOnlyTheFourTraceableDigestLines() throws Exception {
        Session session = register();
        insertStock(session.userId(), "中国平安", "1.601318");
        when(aiEngineClient.watchlistNews(any())).thenReturn(Map.of(
                "source", "CNINFO+HKEX",
                "items", List.of(Map.of(
                        "market", "A_SHARE", "secid", "1.601318", "stockName", "中国平安",
                        "title", "中国平安2026年中期利润分配方案公告",
                        "eventType", "DIVIDEND", "publishedAt", "2026-11-28T00:00:00+08:00",
                        "keyAmount", "30500000000", "url", "https://static.cninfo.com.cn/a.PDF")),
                "failures", List.of(),
                "skipped", 0));

        mockMvc.perform(get("/api/v2/research/watchlist-news").header("Authorization", session.header()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].eventLabel").value("利润分配 / 分红"))
                .andExpect(jsonPath("$.data.items[0].digest.length()").value(4))
                .andExpect(jsonPath("$.data.items[0].digest[0]").value("事件类型：利润分配 / 分红"))
                .andExpect(jsonPath("$.data.items[0].digest[2]").value("关键金额：305 亿（标题原文提取）"))
                .andExpect(jsonPath("$.data.items[0].digest[3]").value("原文：https://static.cninfo.com.cn/a.PDF"));
    }

    @Test
    void anUpstreamOutageIsReportedPerStockInsteadOfReturningNothing() throws Exception {
        Session session = register();
        insertStock(session.userId(), "中国平安", "1.601318");
        when(aiEngineClient.watchlistNews(any())).thenThrow(new RuntimeException("down"));

        mockMvc.perform(get("/api/v2/research/watchlist-news").header("Authorization", session.header()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.failures[0].stockName").value("中国平安"))
                .andExpect(jsonPath("$.data.failures[0].reason").value("公告源暂不可用"));
    }

    @Test
    void aNewsDigestIsSavedAsANewsDigestReport() throws Exception {
        Session session = register();
        String body = objectMapper.writeValueAsString(Map.of(
                "market", "A_SHARE", "secid", "1.601318", "stockName", "中国平安",
                "title", "中国平安2026年中期利润分配方案公告", "eventType", "DIVIDEND",
                "publishedAt", "2026-11-28T00:00:00+08:00", "keyAmount", "30500000000",
                "url", "https://static.cninfo.com.cn/a.PDF"));

        MvcResult result = mockMvc.perform(post("/api/v2/research/watchlist-news/save")
                        .header("Authorization", session.header())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceType").value("NEWS_DIGEST"))
                .andReturn();

        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        String contentMd = node.path("data").path("contentMd").asText();
        assertThat(contentMd).contains("四行摘要直接取自公告原文");
        assertThat(contentMd).contains("标题原文提取");
    }

    @Test
    void discoveryOnlyReturnsEntitiesFromTheCallersOwnPool() throws Exception {
        Session mine = register();
        Session other = register();
        insertStock(mine.userId(), "中国平安", "1.601318");
        insertStock(other.userId(), "别人家的招商银行", "1.600036");

        MvcResult mineResult = mockMvc.perform(get("/api/v2/research/discovery").param("theme", "平安")
                        .header("Authorization", mine.header()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.universeNote")
                        .value(org.hamcrest.Matchers.containsString("不是全市场扫描")))
                .andReturn();
        JsonNode mineData = objectMapper.readTree(mineResult.getResponse().getContentAsString()).path("data");
        assertThat(names(mineData.path("candidates"))).contains("中国平安");
        assertThat(mineData.path("poolSize").asInt()).isGreaterThanOrEqualTo(1);

        // 另一个账号的自选不出现在我的候选里；A/H 对偶清单是公共参考数据，对所有人一致
        MvcResult otherResult = mockMvc.perform(get("/api/v2/research/discovery").param("theme", "平安")
                        .header("Authorization", other.header()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode otherData = objectMapper.readTree(otherResult.getResponse().getContentAsString()).path("data");
        assertThat(names(otherData.path("candidates"))).doesNotContain("别人家的招商银行");
    }

    @Test
    void discoveryMatchesReportTitlesAndSavesAsDiscoveryReport() throws Exception {
        Session session = register();
        insertReport(session.userId(), "1.600036", "招商银行 2026 中期深度研报");

        MvcResult result = mockMvc.perform(get("/api/v2/research/discovery").param("theme", "招商")
                        .header("Authorization", session.header()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode candidates = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("candidates");
        JsonNode target = null;
        for (JsonNode candidate : candidates) {
            if ("1.600036".equals(candidate.path("secid").asText())) {
                target = candidate;
            }
        }
        assertThat(target).isNotNull();
        assertThat(target.path("reasons").toString()).contains("命中「招商」");

        String body = objectMapper.writeValueAsString(Map.of(
                "theme", "招商", "market", "A_SHARE", "secid", "1.600036",
                "name", "招商银行", "reasons", List.of("研报标题命中「招商」"),
                "universeNote", "你的自选 + 研报库标的 + A/H 双重上市清单"));

        mockMvc.perform(post("/api/v2/research/discovery/save")
                        .header("Authorization", session.header())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceType").value("DISCOVERY"))
                .andExpect(jsonPath("$.data.title").value("主题候选：招商 · 招商银行"));
    }

    private static List<String> names(JsonNode candidates) {
        List<String> values = new java.util.ArrayList<>();
        for (JsonNode candidate : candidates) {
            values.add(candidate.path("name").asText());
        }
        return values;
    }

    // ------------------------------------------------------------------ fixtures

    private record Session(String token, Long userId) {
        String header() {
            return "Bearer " + token;
        }
    }

    private Session register() throws Exception {
        String username = "rw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        return new Session(node.path("data").path("token").asText(),
                node.path("data").path("user").path("id").asLong());
    }

    private void insertStock(Long userId, String name, String secid) {
        Stock stock = new Stock();
        stock.setUserId(userId);
        stock.setName(name);
        stock.setMarket("A_SHARE");
        stock.setSecid(secid);
        stock.setCurrency("CNY");
        stock.setBuyLevelsCount(4);
        stock.setSellLevelsCount(3);
        stockMapper.insert(stock);
    }

    private void insertReport(Long userId, String secid, String title) {
        ResearchReport report = new ResearchReport();
        report.setUserId(userId);
        report.setMarket("A_SHARE");
        report.setSecid(secid);
        report.setSourceType("DEEP_RESEARCH");
        report.setTitle(title);
        report.setReportMarkdown("# " + title);
        report.setSanitizedHtml("<h1>" + title + "</h1>");
        report.setStatus("ACTIVE");
        reportMapper.insert(report);
    }
}
