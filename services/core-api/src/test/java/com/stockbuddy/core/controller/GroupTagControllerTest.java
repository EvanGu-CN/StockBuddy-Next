package com.stockbuddy.core.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockbuddy.core.support.EmbeddedRedisSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F-01: many-to-many groups and tags, per-user uniqueness, ordering and isolation.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GroupTagControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.port", () -> EmbeddedRedisSupport.ensureStarted());
        registry.add("spring.data.redis.password", () -> EmbeddedRedisSupport.PASSWORD);
    }

    @BeforeEach
    void cleanTaxonomy() {
        jdbcTemplate.update("DELETE FROM stock_group_members");
        jdbcTemplate.update("DELETE FROM stock_tag_assignments");
        jdbcTemplate.update("DELETE FROM stock_groups");
        jdbcTemplate.update("DELETE FROM stock_tags");
    }

    @Test
    void anonymousRequestIsRejected() throws Exception {
        mockMvc.perform(get("/api/v2/groups"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void groupNameIsUniquePerUserOnly() throws Exception {
        String alice = registerAndLogin();
        String bob = registerAndLogin();

        long groupId = createGroup(alice, "核心持仓", 0);
        mockMvc.perform(post("/api/v2/groups")
                        .header("Authorization", "Bearer " + alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"核心持仓\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // the same name is free for another user
        mockMvc.perform(post("/api/v2/groups")
                        .header("Authorization", "Bearer " + bob)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"核心持仓\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").isNumber());

        mockMvc.perform(get("/api/v2/groups").header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(groupId))
                .andExpect(jsonPath("$.data[0].memberCount").value(0));
    }

    @Test
    void aStockCanBelongToSeveralGroupsAndListOrderFollowsSortOrder() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "1.601318");
        long growth = createGroup(token, "成长", 20);
        long core = createGroup(token, "核心", 10);

        addMembers(token, growth, List.of(stockId));
        addMembers(token, core, List.of(stockId));

        mockMvc.perform(get("/api/v2/groups").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(core))
                .andExpect(jsonPath("$.data[0].name").value("核心"))
                .andExpect(jsonPath("$.data[0].memberCount").value(1))
                .andExpect(jsonPath("$.data[1].id").value(growth))
                .andExpect(jsonPath("$.data[1].memberCount").value(1));

        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].groups.length()").value(2))
                // legacy field keeps working: first group by sort_order
                .andExpect(jsonPath("$.data[0].groupName").value("核心"))
                .andExpect(jsonPath("$.data[0].groups[0].name").value("核心"));
    }

    @Test
    void deletingAGroupRemovesMembershipsButKeepsTheStock() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "1.601318");
        long groupId = createGroup(token, "核心", 0);
        addMembers(token, groupId, List.of(stockId));

        mockMvc.perform(delete("/api/v2/groups/" + groupId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v2/groups").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].groups.length()").value(0))
                .andExpect(jsonPath("$.data[0].groupName").value(nullValue()));
        Integer members = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_group_members", Integer.class);
        org.assertj.core.api.Assertions.assertThat(members).isZero();
    }

    @Test
    void tagSetIsReplacedAndUsageCountsFollow() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "1.601318");
        long value = createTag(token, "价值", "#22c55e");
        long dividend = createTag(token, "高股息", null);

        setTags(token, stockId, List.of(value, dividend))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        setTags(token, stockId, List.of(dividend))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].name").value("高股息"));

        mockMvc.perform(get("/api/v2/tags").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].name").value("价值"))
                .andExpect(jsonPath("$.data[0].color").value("#22c55e"))
                .andExpect(jsonPath("$.data[0].usageCount").value(0))
                .andExpect(jsonPath("$.data[1].usageCount").value(1));

        // an empty list clears every tag of the stock
        setTags(token, stockId, List.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data[0].tags.length()").value(0));
    }

    @Test
    void crossUserGroupTagAndStockAreNotFound() throws Exception {
        String owner = registerAndLogin();
        String other = registerAndLogin();
        long stockId = createStock(owner, "1.601318");
        long groupId = createGroup(owner, "核心", 0);
        long tagId = createTag(owner, "价值", null);
        long otherStock = createStock(other, "1.600519");

        mockMvc.perform(put("/api/v2/groups/" + groupId)
                        .header("Authorization", "Bearer " + other)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"偷来的\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/v2/groups/" + groupId)
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v2/groups/" + groupId + "/members")
                        .header("Authorization", "Bearer " + other)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stockIds\":[" + otherStock + "]}"))
                .andExpect(status().isNotFound());

        // the other user's own stock cannot borrow a foreign tag
        setTags(other, otherStock, List.of(tagId))
                .andExpect(status().isNotFound());

        // and a foreign stock cannot be tagged at all
        setTags(other, stockId, List.of())
                .andExpect(status().isNotFound());
    }

    @Test
    void legacyGroupNameRequestStillCreatesAndAssignsTheGroup() throws Exception {
        String token = registerAndLogin();
        long stockId = createStock(token, "1.601318", "核心持仓");

        mockMvc.perform(get("/api/v2/stocks").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].groupName").value("核心持仓"))
                .andExpect(jsonPath("$.data[0].groups.length()").value(1))
                .andExpect(jsonPath("$.data[0].groups[0].name").value("核心持仓"));
        mockMvc.perform(get("/api/v2/groups").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].memberCount").value(1));

        // updating with another legacy group name moves the stock instead of duplicating
        mockMvc.perform(put("/api/v2/stocks/" + stockId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stockPayload("1.601318", "成长仓位")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.groupName").value("成长仓位"))
                .andExpect(jsonPath("$.data.groups.length()").value(1));
    }

    @Test
    void groupRenameAndSortOrderUpdate() throws Exception {
        String token = registerAndLogin();
        long groupId = createGroup(token, "核心", 5);

        mockMvc.perform(put("/api/v2/groups/" + groupId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"核心仓\",\"sortOrder\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("核心仓"))
                .andExpect(jsonPath("$.data.sortOrder").value(1));
    }

    @Test
    void blankNameIsRejectedWith400() throws Exception {
        String token = registerAndLogin();
        mockMvc.perform(post("/api/v2/groups")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    // ------------------------------------------------------------------ helpers

    private org.springframework.test.web.servlet.ResultActions setTags(String token, long stockId,
                                                                       List<Long> tagIds) throws Exception {
        return mockMvc.perform(post("/api/v2/stocks/" + stockId + "/tags")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("tagIds", tagIds))));
    }

    private long createGroup(String token, String name, int sortOrder) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sortOrder", sortOrder);
        MvcResult result = mockMvc.perform(post("/api/v2/groups")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private long createTag(String token, String name, String color) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("color", color);
        MvcResult result = mockMvc.perform(post("/api/v2/tags")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private void addMembers(String token, long groupId, List<Long> stockIds) throws Exception {
        mockMvc.perform(post("/api/v2/groups/" + groupId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("stockIds", stockIds))))
                .andExpect(status().isOk());
    }

    private String stockPayload(String secid, String groupName) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "中国平安");
        payload.put("market", "A_SHARE");
        payload.put("secid", secid);
        payload.put("groupName", groupName);
        payload.put("buyLevelsCount", 2);
        payload.put("sellLevelsCount", 2);
        payload.put("buyPrice1", "55.00");
        payload.put("buyPrice2", "52.00");
        payload.put("sellPrice1", "68.00");
        payload.put("sellPrice2", "72.00");
        return objectMapper.writeValueAsString(payload);
    }

    private long createStock(String token, String secid) throws Exception {
        return createStock(token, secid, null);
    }

    private long createStock(String token, String secid, String groupName) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v2/stocks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stockPayload(secid, groupName)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    private String registerAndLogin() throws Exception {
        String username = "gt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String body = objectMapper.writeValueAsString(Map.of("username", username, "password", "secret123"));
        MvcResult result = mockMvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }
}
