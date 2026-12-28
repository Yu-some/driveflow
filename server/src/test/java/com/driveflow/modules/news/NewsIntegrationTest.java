package com.driveflow.modules.news;

import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** T03：草稿/定时发布/生效/到期/撤下窗口及资讯管理权限。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class NewsIntegrationTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean Clock clock;

    final String tag = "n-" + UUID.randomUUID().toString().substring(0, 8);
    final List<Long> accounts = new ArrayList<>();
    final List<Long> articles = new ArrayList<>();
    UserView admin, user;

    private UserView account(String suffix, String role) {
        String name = tag + "-" + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,?,?,?,'ACTIVE')",
                name, "!", name, role);
        long id = db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
        accounts.add(id);
        return new UserView(String.valueOf(id), name, name, role, "ACTIVE");
    }

    private void prepareData() {
        admin = account("admin", "ADMIN");
        user = account("user", "USER");
    }

    @AfterEach
    void cleanup() {
        for (Long id : articles) {
            db.update("DELETE FROM admin_audit WHERE target_type='NEWS' AND target_id=?", id);
            db.update("DELETE FROM news WHERE id=?", id);
        }
        for (Long id : accounts) {
            db.update("DELETE FROM admin_audit WHERE actor_id=? OR (target_type='USER' AND target_id=?)", id, id);
            db.update("DELETE FROM idempotency_record WHERE actor_id=?", id);
            db.update("DELETE FROM user_account WHERE id=?", id);
        }
    }

    private RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray()).get("data");
    }

    private long create(Map<String, Object> body) throws Exception {
        MvcResult result = http.perform(post("/api/v1/admin/news").with(as(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated()).andReturn();
        long id = Long.parseLong(data(result).get("id").asText());
        articles.add(id);
        return id;
    }

    private ResultActions edit(long id, Object body) throws Exception {
        return http.perform(patch("/api/v1/admin/news/" + id).with(as(admin))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private boolean feedContains(long id, int size) throws Exception {
        MvcResult result = http.perform(get("/api/v1/news").param("size", String.valueOf(size)))
                .andExpect(status().isOk()).andReturn();
        for (JsonNode item : json.readTree(result.getResponse().getContentAsByteArray()).at("/data/items")) {
            if (item.path("id").asText().equals(String.valueOf(id))) return true;
        }
        return false;
    }

    @Test
    void publicVisibilityFollowsExactPublishAndExpiryWindow() throws Exception {
        prepareData();
        Instant t0 = Instant.parse("2027-01-04T00:00:00Z");
        doReturn(t0).when(clock).instant();
        String secretBody = "这是仅在发布期内返回的虚构正文";

        http.perform(post("/api/v1/admin/news").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("title", "越权", "body", "不应写入", "category", "NEWS"))))
                .andExpect(status().isUnauthorized());
        http.perform(post("/api/v1/admin/news").with(as(user)).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("title", "越权", "body", "不应写入", "category", "NEWS"))))
                .andExpect(status().isForbidden());
        http.perform(get("/api/v1/admin/news").with(as(user))).andExpect(status().isForbidden());
        http.perform(get("/api/v1/news")).andExpect(status().isOk());

        long id = create(Map.of("title", "  周末出发指南  ", "body", "  " + secretBody + "  ", "category", "NEWS"));
        http.perform(get("/api/v1/admin/news/" + id).with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.title").value("周末出发指南"))
                .andExpect(jsonPath("$.data.body").value(secretBody))
                .andExpect(jsonPath("$.data.category").value("NEWS"))
                .andExpect(jsonPath("$.data.publishAt").doesNotExist())
                .andExpect(jsonPath("$.data.expireAt").doesNotExist());
        MvcResult adminList = http.perform(get("/api/v1/admin/news").with(as(admin)).param("size", "100"))
                .andExpect(status().isOk()).andReturn();
        boolean listed = false;
        for (JsonNode item : json.readTree(adminList.getResponse().getContentAsByteArray()).at("/data/items")) {
            if (item.path("id").asText().equals(String.valueOf(id))) {
                listed = true;
                assertEquals("DRAFT", item.path("status").asText());
            }
        }
        assertTrue(listed, "管理员列表应包含刚创建的草稿");

        assertFalse(feedContains(id, 100), "草稿不应公开");
        MvcResult hidden = http.perform(get("/api/v1/news/" + id)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NEWS_NOT_FOUND")).andReturn();
        assertFalse(hidden.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains(secretBody));

        // 发布缺少时间、到期不晚于发布均拒绝，且保持草稿不变。
        http.perform(patch("/api/v1/admin/news/" + id).with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("status", "PUBLISHED"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PUBLISH_TIME_REQUIRED"));
        Instant publishAt = t0.plus(1, ChronoUnit.HOURS);
        Instant expireAt = t0.plus(3, ChronoUnit.HOURS);
        for (Object bad : List.of(
                Map.of("status", "PUBLISHED", "publishAt", publishAt, "expireAt", publishAt),
                Map.of("status", "PUBLISHED", "publishAt", publishAt, "expireAt", t0.plus(30, ChronoUnit.MINUTES)),
                Map.of("expireAt", publishAt))) {
            http.perform(patch("/api/v1/admin/news/" + id).with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(bad)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PUBLISH_WINDOW"));
        }
        http.perform(get("/api/v1/admin/news/" + id).with(as(admin)))
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.publishAt").doesNotExist());

        edit(id, Map.of("status", "PUBLISHED", "publishAt", publishAt, "expireAt", expireAt))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PUBLISHED"));
        http.perform(get("/api/v1/admin/news/" + id).with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.publishAt").value("2027-01-04T01:00:00Z"))
                .andExpect(jsonPath("$.data.expireAt").value("2027-01-04T03:00:00Z"));

        assertFalse(feedContains(id, 100), "发布时刻之前不可见");
        http.perform(get("/api/v1/news/" + id)).andExpect(status().isNotFound());

        Instant justBefore = publishAt.minusSeconds(1);
        doReturn(justBefore).when(clock).instant();
        assertFalse(feedContains(id, 100));

        doReturn(publishAt).when(clock).instant();
        assertTrue(feedContains(id, 100), "到达发布时间即可见");
        http.perform(get("/api/v1/news/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(String.valueOf(id)))
                .andExpect(jsonPath("$.data.body").value(secretBody))
                .andExpect(jsonPath("$.data.publishAt").value("2027-01-04T01:00:00Z"))
                .andExpect(jsonPath("$.data.expireAt").value("2027-01-04T03:00:00Z"));

        doReturn(t0.plus(2, ChronoUnit.HOURS)).when(clock).instant();
        assertTrue(feedContains(id, 100), "发布期内可见");
        edit(id, Map.of("title", "周末出发指南（更新）"))
                .andExpect(status().isOk());
        doReturn(expireAt).when(clock).instant();
        assertFalse(feedContains(id, 100), "到达到期时刻立即不可见");
        http.perform(get("/api/v1/news/" + id)).andExpect(status().isNotFound());
        http.perform(get("/api/v1/admin/news/" + id).with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.title").value("周末出发指南（更新）"));

        // 可选到期时间可以显式传 null 清除，清除后不再受原到期窗口限制。
        java.util.Map<String, Object> clearExpiry = new java.util.LinkedHashMap<>();
        clearExpiry.put("expireAt", null);
        edit(id, clearExpiry).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expireAt").doesNotExist());
        assertTrue(feedContains(id, 100), "清除到期时间后应重新可见");
        doReturn(t0.plus(10, ChronoUnit.DAYS)).when(clock).instant();
        assertTrue(feedContains(id, 100), "无到期时间表示不限期");

        doReturn(t0.plus(2, ChronoUnit.HOURS)).when(clock).instant();
        edit(id, Map.of("status", "WITHDRAWN")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("WITHDRAWN"));
        assertFalse(feedContains(id, 100), "撤下立即生效");
        MvcResult withdrawn = http.perform(get("/api/v1/news/" + id)).andExpect(status().isNotFound()).andReturn();
        assertFalse(withdrawn.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains(secretBody));
        http.perform(get("/api/v1/admin/news/" + id).with(as(admin)))
                .andExpect(jsonPath("$.data.status").value("WITHDRAWN"));

        assertEquals(List.of("NEWS_CREATE", "NEWS_PUBLISH", "NEWS_UPDATE", "NEWS_UPDATE", "NEWS_WITHDRAW"),
                db.queryForList(
                "SELECT action FROM admin_audit WHERE target_type='NEWS' AND target_id=? ORDER BY id",
                String.class, id));
        String summaries = String.valueOf(db.queryForList(
                "SELECT summary FROM admin_audit WHERE target_type='NEWS' AND target_id=? ORDER BY id",
                String.class, id));
        assertTrue(summaries.contains("publishAt"));
        assertTrue(summaries.contains("expireAt"));
    }

    @Test
    void invalidInputsAndFiltersDoNotChangeStoredDraft() throws Exception {
        prepareData();
        long before = db.queryForObject("SELECT COUNT(*) FROM news", Long.class);
        for (Object bad : List.of(
                Map.of("title", "   ", "body", "正文", "category", "NEWS"),
                Map.of("title", "标题", "body", "   ", "category", "NEWS"),
                Map.of("title", "标题", "body", "正文", "category", "OTHER"),
                Map.of("title", "标题", "body", "正文"),
                Map.of("title", "标题", "body", "正文", "category", "NEWS", "extra", "不允许"))) {
            http.perform(post("/api/v1/admin/news").with(as(admin)).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(bad)))
                    .andExpect(status().isBadRequest());
        }
        assertEquals(before, db.queryForObject("SELECT COUNT(*) FROM news", Long.class));

        long id = create(Map.of("title", "原始标题", "body", "原始正文", "category", "NEWS"));
        for (Object bad : List.of(
                Map.of(),
                Map.of("title", "   "),
                Map.of("body", "   "),
                Map.of("status", "ARCHIVED"),
                Map.of("publishAt", "not-a-time"),
                Map.of("status", "PUBLISHED"),
                Map.of("status", "PUBLISHED", "publishAt", "2027-01-04T01:00:00Z", "expireAt", "2027-01-04T01:00:00Z"),
                Map.of("status", "PUBLISHED", "publishAt", "2027-01-04T02:00:00Z", "expireAt", "2027-01-04T01:00:00Z"),
                Map.of("extra", "不允许"),
                Map.of("category", "PROMOTION"))) {
            edit(id, bad).andExpect(status().isBadRequest());
        }
        http.perform(get("/api/v1/admin/news/" + id).with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.title").value("原始标题"))
                .andExpect(jsonPath("$.data.body").value("原始正文"))
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.publishAt").doesNotExist());
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM admin_audit WHERE target_type='NEWS' AND target_id=?", Integer.class, id));

        http.perform(get("/api/v1/news").param("unknown", "1")).andExpect(status().isBadRequest());
        http.perform(get("/api/v1/news").param("page", "0")).andExpect(status().isBadRequest());
        http.perform(get("/api/v1/news").param("size", "101")).andExpect(status().isBadRequest());
        http.perform(get("/api/v1/admin/news").with(as(admin)).param("status", "DRAFT"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        http.perform(get("/api/v1/news/999999999")).andExpect(status().isNotFound());
        http.perform(get("/api/v1/admin/news/999999999").with(as(admin))).andExpect(status().isNotFound());
        edit(999999999L, Map.of("title", "不存在")).andExpect(status().isNotFound());
    }
}
