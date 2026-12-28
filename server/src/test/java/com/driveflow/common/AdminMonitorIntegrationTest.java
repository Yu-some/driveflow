package com.driveflow.common;

import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 稳定性监测仅管理员可读，并返回可核对的进程、CPU、内存和连接池快照。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class AdminMonitorIntegrationTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    final String tag = "mon-" + UUID.randomUUID().toString().substring(0, 8);
    final List<Long> accounts = new ArrayList<>();

    private UserView account(String suffix, String role) {
        String name = tag + "-" + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        long id = db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
        accounts.add(id);
        return new UserView(String.valueOf(id), name, name, role, "ACTIVE");
    }

    private RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    @AfterEach
    void cleanup() {
        for (Long id : accounts) {
            db.update("DELETE FROM admin_audit WHERE actor_id=? OR (target_type='USER' AND target_id=?)", id, id);
            db.update("DELETE FROM idempotency_record WHERE actor_id=?", id);
            db.update("DELETE FROM user_account WHERE id=?", id);
        }
    }

    @Test
    void monitorRequiresAdminAndReportsLiveRuntimeAndPoolMetrics() throws Exception {
        UserView user = account("user", "USER");
        UserView admin = account("admin", "ADMIN");
        http.perform(get("/api/v1/admin/monitor")).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/admin/monitor").with(as(user))).andExpect(status().isForbidden());
        MvcResult result = http.perform(get("/api/v1/admin/monitor").with(as(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.process.pid").isNumber())
                .andExpect(jsonPath("$.data.process.uptimeMs").isNumber())
                .andExpect(jsonPath("$.data.process.availableProcessors").isNumber())
                .andExpect(jsonPath("$.data.cpu.processTimeMs").isNumber())
                .andExpect(jsonPath("$.data.memory.heapUsedBytes").isNumber())
                .andExpect(jsonPath("$.data.memory.heapMaxBytes").isNumber())
                .andExpect(jsonPath("$.data.threads.live").isNumber())
                .andExpect(jsonPath("$.data.connectionPool.active").isNumber())
                .andExpect(jsonPath("$.data.connectionPool.idle").isNumber())
                .andExpect(jsonPath("$.data.connectionPool.total").isNumber())
                .andExpect(jsonPath("$.data.connectionPool.awaiting").isNumber())
                .andExpect(jsonPath("$.data.connectionPool.max").isNumber())
                .andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsByteArray()).at("/data");
        assertTrue(data.at("/process/pid").asLong() > 0);
        assertTrue(data.at("/process/uptimeMs").asLong() > 0);
        assertTrue(Instant.parse(data.at("/process/startedAt").asText()).isBefore(Instant.parse(data.at("/timestamp").asText()).plusSeconds(1)));
        assertTrue(data.at("/memory/heapUsedBytes").asLong() >= 0);
        assertTrue(data.at("/memory/heapMaxBytes").asLong() > 0);
        assertTrue(data.at("/threads/live").asInt() > 0);
        assertTrue(data.at("/connectionPool/max").asInt() >= data.at("/connectionPool/total").asInt());
        assertTrue(data.at("/connectionPool/total").asInt() >= data.at("/connectionPool/active").asInt());
        String body = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(body.contains("email"));
        assertFalse(body.contains(tag));
        assertFalse(body.contains("jdbc:mysql"));
    }
}
