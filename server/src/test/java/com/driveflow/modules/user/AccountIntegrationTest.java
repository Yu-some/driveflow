package com.driveflow.modules.user;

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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** T01：注册、本人资料、管理员维护、停用使旧会话失效与审计脱敏。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class AccountIntegrationTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;

    final List<Long> created = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long id : created) {
            db.update("DELETE FROM admin_audit WHERE actor_id=? OR (target_type='USER' AND target_id=?)", id, id);
            db.update("DELETE FROM idempotency_record WHERE actor_id=?", id);
            db.update("DELETE FROM user_account WHERE id=?", id);
        }
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray()).get("data");
    }

    private static String newPhone() {
        return "139" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }

    private JsonNode register(String suffix, String password) throws Exception {
        String username = newPhone();
        MvcResult result = http.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "username", "  " + username + "  ",
                                "password", password,
                                "nickname", "  用户" + suffix + "  "))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.username").value(username))
                .andExpect(jsonPath("$.data.nickname").value("用户" + suffix))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.phone").value(username))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.tokenVersion").doesNotExist())
                .andReturn();
        JsonNode value = data(result);
        long id = Long.parseLong(value.get("id").asText());
        created.add(id);
        assertEquals(username, db.queryForObject("SELECT username FROM user_account WHERE id=?", String.class, id));
        assertEquals(username, db.queryForObject("SELECT phone FROM user_account WHERE id=?", String.class, id));
        return value;
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = http.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.passwordHash").doesNotExist())
                .andReturn();
        JsonNode value = data(result);
        assertFalse(value.path("user").has("passwordHash"));
        return value.get("accessToken").asText();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    @Test
    void registrationUsesSafeDefaultsAndProfilePatchWhitelistsFields() throws Exception {
        String username = newPhone();
        String password = "only-a-fixture-password";
        MvcResult registered = http.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "username", "  " + username + "  ",
                                "password", password,
                                "nickname", "  资料用户  "))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.username").value(username))
                .andExpect(jsonPath("$.data.nickname").value("资料用户"))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.phone").value(username))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.tokenVersion").doesNotExist())
                .andReturn();
        long id = Long.parseLong(data(registered).get("id").asText());
        created.add(id);

        Map<String, Object> stored = db.queryForMap(
                "SELECT password_hash, role, status, token_version FROM user_account WHERE id=?", id);
        assertNotEquals(password, stored.get("password_hash"));
        assertTrue(String.valueOf(stored.get("password_hash")).startsWith("$2"));
        assertTrue(passwords.matches(password, String.valueOf(stored.get("password_hash"))));
        assertEquals("USER", stored.get("role"));
        assertEquals("ACTIVE", stored.get("status"));
        assertEquals(0, ((Number) stored.get("token_version")).intValue());

        // 公开注册不能通过额外的 role 字段提权，也不能重复占用手机号；非法手机号被拒绝。
        String elevatedPhone = newPhone();
        http.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", elevatedPhone,
                                "password", password, "nickname", "越权", "role", "ADMIN"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data").doesNotExist());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM user_account WHERE username=?",
                Integer.class, elevatedPhone));
        http.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", "1380000",
                                "password", password, "nickname", "非法手机号"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ACCOUNT_PHONE"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM user_account WHERE username='1380000'",
                Integer.class));
        http.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", " " + username + " ",
                                "password", password, "nickname", "重名"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("USERNAME_TAKEN"));
        String longPasswordPhone = newPhone();
        http.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", longPasswordPhone,
                                "password", "密".repeat(36), "nickname", "长密码"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PASSWORD"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM user_account WHERE username=?",
                Integer.class, longPasswordPhone));

        String token = login(username, password);
        http.perform(get("/api/v1/me")).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/me").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(String.valueOf(id)))
                .andExpect(jsonPath("$.data.phone").value(username))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist());

        MvcResult patched = http.perform(patch("/api/v1/me").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "nickname", "  新昵称  ", "phone", " 13800001234 "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("新昵称"))
                .andExpect(jsonPath("$.data.phone").value("13800001234"))
                .andReturn();
        assertEquals("新昵称", data(patched).get("nickname").asText());
        assertEquals("新昵称", db.queryForObject("SELECT nickname FROM user_account WHERE id=?", String.class, id));
        assertEquals("13800001234", db.queryForObject("SELECT phone FROM user_account WHERE id=?", String.class, id));
        http.perform(get("/api/v1/me").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phone").value("13800001234"));

        // 本人资料只能修改声明的两个字段。
        for (String forbidden : List.of(
                "{\"role\":\"ADMIN\",\"nickname\":\"被改\"}",
                "{\"username\":\"changed\",\"nickname\":\"被改\"}",
                "{\"status\":\"DISABLED\"}",
                "{}")) {
            http.perform(patch("/api/v1/me").header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON).content(forbidden))
                    .andExpect(status().isBadRequest());
        }
        assertEquals("USER", db.queryForObject("SELECT role FROM user_account WHERE id=?", String.class, id));
        assertEquals("新昵称", db.queryForObject("SELECT nickname FROM user_account WHERE id=?", String.class, id));

        // 空字符串清除可选联系电话；空白昵称被拒绝且不覆盖原值。
        http.perform(patch("/api/v1/me").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"phone\":\"   \"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.phone").doesNotExist());
        assertNull(db.queryForObject("SELECT phone FROM user_account WHERE id=?", String.class, id));
        http.perform(patch("/api/v1/me").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nickname\":\"   \"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_NICKNAME"));
        assertEquals("新昵称", db.queryForObject("SELECT nickname FROM user_account WHERE id=?", String.class, id));

        http.perform(post("/api/v1/auth/logout").header("Authorization", bearer(token)))
                .andExpect(status().isOk());
        http.perform(get("/api/v1/me").header("Authorization", bearer(token)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminListsAndUpdatesAccountsWithAuditAndRevocation() throws Exception {
        String password = "only-a-fixture-password";
        JsonNode memberReg = register("member", password);
        JsonNode adminReg = register("admin", password);
        long member = Long.parseLong(memberReg.get("id").asText());
        long admin = Long.parseLong(adminReg.get("id").asText());
        String memberPhone = memberReg.get("username").asText();
        String adminPhone = adminReg.get("username").asText();
        db.update("UPDATE user_account SET role='ADMIN' WHERE id=?", admin);
        String memberToken = login(memberPhone, password);
        String adminToken = login(adminPhone, password);
        String memberPath = "/api/v1/admin/users/" + member;

        http.perform(get("/api/v1/admin/users")).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/admin/users").header("Authorization", bearer(memberToken)))
                .andExpect(status().isForbidden());
        http.perform(patch(memberPath).header("Authorization", bearer(memberToken))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nickname\":\"自改\"}"))
                .andExpect(status().isForbidden());
        http.perform(get("/api/v1/admin/users").header("Authorization", bearer(adminToken))
                .param("username", memberPhone).param("status", "ACTIVE").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(String.valueOf(member)))
                .andExpect(jsonPath("$.data.items[0].passwordHash").doesNotExist());
        for (String query : List.of("?unknown=1", "?status=LOCKED", "?page=0", "?size=101")) {
            http.perform(get("/api/v1/admin/users" + query).header("Authorization", bearer(adminToken)))
                    .andExpect(status().isBadRequest());
        }

        MvcResult updated = http.perform(patch(memberPath).header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "nickname", "  管理员命名  ", "phone", " 13912345678 "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("管理员命名"))
                .andExpect(jsonPath("$.data.phone").value("13912345678"))
                .andReturn();
        String updateRequest = updated.getResponse().getHeader("X-Request-ID");
        assertNotNull(updateRequest);
        assertEquals("管理员命名", db.queryForObject("SELECT nickname FROM user_account WHERE id=?", String.class, member));
        assertEquals("13912345678", db.queryForObject("SELECT phone FROM user_account WHERE id=?", String.class, member));
        Map<String, Object> updateAudit = db.queryForMap(
                "SELECT action, summary, request_id FROM admin_audit WHERE target_type='USER' AND target_id=? ORDER BY id DESC LIMIT 1",
                member);
        assertEquals("USER_UPDATE", updateAudit.get("action"));
        assertEquals(updateRequest, updateAudit.get("request_id"));
        String updateSummary = String.valueOf(updateAudit.get("summary"));
        assertTrue(updateSummary.contains("phone"));
        assertTrue(updateSummary.contains("5678"));
        assertFalse(updateSummary.contains("13912345678"));
        assertFalse(updateSummary.contains(password));

        // 不可修改字段、非法状态和空修改均不生效。
        for (String invalid : List.of(
                "{\"role\":\"ADMIN\"}", "{\"username\":\"other\"}", "{\"status\":\"LOCKED\"}", "{}")) {
            http.perform(patch(memberPath).header("Authorization", bearer(adminToken))
                            .contentType(MediaType.APPLICATION_JSON).content(invalid))
                    .andExpect(status().isBadRequest());
        }
        assertEquals("USER", db.queryForObject("SELECT role FROM user_account WHERE id=?", String.class, member));
        assertEquals("管理员命名", db.queryForObject("SELECT nickname FROM user_account WHERE id=?", String.class, member));
        http.perform(patch("/api/v1/admin/users/999999999").header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nickname\":\"不存在\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));

        int versionBefore = db.queryForObject("SELECT token_version FROM user_account WHERE id=?", Integer.class, member);
        http.perform(get("/api/v1/me").header("Authorization", bearer(memberToken))).andExpect(status().isOk());
        http.perform(patch(memberPath).header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DISABLED\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DISABLED"));
        int versionAfter = db.queryForObject("SELECT token_version FROM user_account WHERE id=?", Integer.class, member);
        assertEquals(versionBefore + 1, versionAfter);
        http.perform(get("/api/v1/me").header("Authorization", bearer(memberToken)))
                .andExpect(status().isUnauthorized());
        http.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", memberPhone, "password", password))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("LOGIN_FAILED"));
        http.perform(get("/api/v1/admin/users").header("Authorization", bearer(adminToken))
                .param("username", memberPhone).param("status", "DISABLED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        assertEquals("USER_DISABLE", db.queryForObject(
                "SELECT action FROM admin_audit WHERE target_type='USER' AND target_id=? ORDER BY id DESC LIMIT 1",
                String.class, member));

        // 重新启用后旧令牌仍失效，必须重新登录取得新版本令牌。
        http.perform(patch(memberPath).header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"ACTIVE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ACTIVE"));
        http.perform(get("/api/v1/me").header("Authorization", bearer(memberToken)))
                .andExpect(status().isUnauthorized());
        String freshToken = login(memberPhone, password);
        http.perform(get("/api/v1/me").header("Authorization", bearer(freshToken)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ACTIVE"));
        assertEquals(List.of("USER_ENABLE", "USER_DISABLE", "USER_UPDATE"), db.queryForList(
                "SELECT action FROM admin_audit WHERE target_type='USER' AND target_id=? ORDER BY id DESC",
                String.class, member));
        String allAudits = String.valueOf(db.queryForList(
                "SELECT summary FROM admin_audit WHERE target_type='USER' AND target_id=?", String.class, member));
        assertFalse(allAudits.contains(password));
        assertFalse(allAudits.contains("13912345678"));
    }
}
