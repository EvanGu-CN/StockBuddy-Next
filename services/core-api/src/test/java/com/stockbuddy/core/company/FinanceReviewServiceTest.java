package com.stockbuddy.core.company;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.client.AiEngineClient;
import com.stockbuddy.core.company.domain.FinanceReview;
import com.stockbuddy.core.company.service.FinanceReviewService;
import com.stockbuddy.core.domain.entity.AiValuation;
import com.stockbuddy.core.domain.entity.Stock;
import com.stockbuddy.core.domain.entity.StockPriceHistory;
import com.stockbuddy.core.domain.mapper.AiValuationMapper;
import com.stockbuddy.core.domain.mapper.StockMapper;
import com.stockbuddy.core.domain.mapper.StockPriceHistoryMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Boundary matrix for the "财报待复核" verdict (design doc §7.2).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FinanceReviewServiceTest {

    private static final LocalDate REPORT_DATE = LocalDate.of(2026, 9, 30);
    private static final LocalDateTime LADDER_BEFORE = LocalDateTime.of(2026, 8, 12, 10, 0);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FinanceReviewService reviewService;

    @Autowired
    private StockMapper stockMapper;

    @Autowired
    private StockPriceHistoryMapper historyMapper;

    @Autowired
    private AiValuationMapper valuationMapper;

    @MockBean
    private AiEngineClient aiEngineClient;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void resetUpstream() {
        reset(aiEngineClient);
    }

    @Test
    void reportNewerThanTheLadderChangeNeedsReview() throws Exception {
        Stock stock = createStock("1.601318", "A_SHARE");
        setLadderDate(stock.getId(), LADDER_BEFORE);

        FinanceReview review = reviewService.evaluate(stockMapper.selectById(stock.getId()), REPORT_DATE);

        assertThat(review.needed()).isTrue();
        assertThat(review.reportDate()).isEqualTo("2026-09-30");
        assertThat(review.ladderDate()).isEqualTo("2026-08-12");
        assertThat(review.reason()).contains("建议复核买卖档位");
    }

    @Test
    void reportOnTheSameDayAsTheLadderChangeIsNotFlagged() throws Exception {
        Stock stock = createStock("1.601319", "A_SHARE");
        setLadderDate(stock.getId(), REPORT_DATE.atTime(14, 30));

        FinanceReview review = reviewService.evaluate(stockMapper.selectById(stock.getId()), REPORT_DATE);

        assertThat(review.needed()).isFalse();
        assertThat(review.reason()).contains("档位已覆盖最新财报");
    }

    @Test
    void reportOlderThanTheLadderChangeIsNotFlagged() throws Exception {
        Stock stock = createStock("1.601320", "A_SHARE");
        setLadderDate(stock.getId(), LocalDateTime.of(2026, 10, 20, 9, 0));

        FinanceReview review = reviewService.evaluate(stockMapper.selectById(stock.getId()), REPORT_DATE);

        assertThat(review.needed()).isFalse();
        assertThat(review.ladderDate()).isEqualTo("2026-10-20");
    }

    @Test
    void stockWithoutEffectiveLevelsNeverNeedsReview() throws Exception {
        Stock seeded = createStock("1.601321", "A_SHARE");
        Stock unconfigured = unconfiguredStock(seeded.getUserId());

        FinanceReview review = reviewService.evaluate(unconfigured, REPORT_DATE);

        assertThat(review.needed()).isFalse();
        assertThat(review.reason()).contains("尚未配置有效买卖档位");
    }

    @Test
    void valuationOlderThanTheReportIsFlagged() throws Exception {
        Stock stock = createStock("1.601322", "A_SHARE");
        setLadderDate(stock.getId(), LADDER_BEFORE);
        insertValuation(stock, LocalDate.of(2026, 8, 31));

        FinanceReview review = reviewService.evaluate(stockMapper.selectById(stock.getId()), REPORT_DATE);

        assertThat(review.needed()).isTrue();
        assertThat(review.valOlder()).isTrue();
        assertThat(review.reason()).contains("早于财报，建议重新估值");
    }

    @Test
    void valuationNewerThanTheReportIsNotFlagged() throws Exception {
        Stock stock = createStock("1.601323", "A_SHARE");
        setLadderDate(stock.getId(), LADDER_BEFORE);
        insertValuation(stock, LocalDate.of(2026, 10, 15));

        FinanceReview review = reviewService.evaluate(stockMapper.selectById(stock.getId()), REPORT_DATE);

        assertThat(review.valOlder()).isFalse();
    }

    @Test
    void missingReportDateNeverNeedsReview() throws Exception {
        Stock stock = createStock("1.601324", "A_SHARE");
        setLadderDate(stock.getId(), LADDER_BEFORE);

        FinanceReview review = reviewService.evaluate(stockMapper.selectById(stock.getId()), null);

        assertThat(review.needed()).isFalse();
        assertThat(review.valOlder()).isFalse();
        assertThat(review.reason()).isEqualTo("暂无财报数据");
    }

    private void setLadderDate(Long stockId, LocalDateTime moment) {
        historyMapper.update(null, new LambdaUpdateWrapper<StockPriceHistory>()
                .eq(StockPriceHistory::getStockId, stockId)
                .set(StockPriceHistory::getCreatedAt, moment));
    }

    private Stock unconfiguredStock(Long userId) {
        Stock stock = new Stock();
        stock.setUserId(userId);
        stock.setName("未配置标的");
        stock.setMarket("A_SHARE");
        stock.setSecid("1.600000");
        stock.setCurrency("CNY");
        stock.setBuyLevelsCount(0);
        stock.setSellLevelsCount(0);
        stock.setDeleted(0);
        stockMapper.insert(stock);
        return stock;
    }

    private void insertValuation(Stock stock, LocalDate dataAsOf) {
        AiValuation valuation = new AiValuation();
        valuation.setUserId(stock.getUserId());
        valuation.setBatchId("batch-" + UUID.randomUUID().toString().substring(0, 8));
        valuation.setMarket(stock.getMarket());
        valuation.setSecid(stock.getSecid());
        valuation.setStockName(stock.getName());
        valuation.setCurrency(stock.getCurrency());
        valuation.setEngineVersion("test-engine");
        valuation.setDataAsOf(dataAsOf);
        valuation.setWeightedValue(new BigDecimal("60.000"));
        valuation.setUncertainty("MEDIUM");
        valuation.setFullReportMd("# report");
        valuation.setSanitizedHtml("<p>report</p>");
        valuation.setStructureStatus("OK");
        valuation.setCreatedAt(LocalDateTime.now());
        valuationMapper.insert(valuation);
    }

    private Stock createStock(String secid, String market) throws Exception {
        String token = registerAndLogin();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "中国平安");
        payload.put("market", market);
        payload.put("secid", secid);
        payload.put("groupName", "核心");
        payload.put("buyLevelsCount", 4);
        payload.put("sellLevelsCount", 3);
        payload.put("buyPrice1", "55.00");
        payload.put("buyPrice2", "52.00");
        payload.put("buyPrice3", "49.00");
        payload.put("buyPrice4", "45.00");
        payload.put("sellPrice1", "68.00");
        payload.put("sellPrice2", "72.00");
        payload.put("sellPrice3", "78.00");

        MvcResult result = mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return stockMapper.selectById(body.path("data").path("id").asLong());
    }

    private String registerAndLogin() throws Exception {
        String username = "fr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
    }
}
