package com.driveflow;

import com.driveflow.common.IdempotencyService;
import com.driveflow.common.IdempotencyService.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class FoundationIntegrationTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @Autowired IdempotencyService retries;
    @Autowired TransactionTemplate tx;
    @Autowired RepositoryService repository;
    @Autowired RuntimeService runtime;
    @Autowired TaskService tasks;

    private long account(String name, String role) {
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,?,?,?,'ACTIVE')",
                name, passwords.encode("only-in-transaction"), name, role);
        return db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
    }

    private String login(String name) throws Exception {
        var result = http.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", name, "password", "only-in-transaction"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.user.passwordHash").doesNotExist())
                .andReturn().getResponse();
        return "Bearer " + json.readTree(result.getContentAsByteArray()).at("/data/accessToken").asText();
    }

    @Test
    @Transactional
    void rolesAndRevocation() throws Exception {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        account("test-driver", "USER");
        account("test-admin", "ADMIN");
        http.perform(get("/api/v1/me")).andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Request-ID")).andExpect(jsonPath("$.requestId").isNotEmpty());
        http.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        String user = login("test-driver");
        http.perform(get("/api/v1/me").header("Authorization", user)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("USER"));
        http.perform(get("/api/v1/admin/health").header("Authorization", user)).andExpect(status().isForbidden());
        String admin = login("test-admin");
        http.perform(get("/api/v1/admin/health").header("Authorization", admin)).andExpect(status().isOk());
        http.perform(post("/api/v1/auth/logout").header("Authorization", user)).andExpect(status().isOk());
        http.perform(get("/api/v1/me").header("Authorization", user)).andExpect(status().isUnauthorized());
        db.update("UPDATE user_account SET status='DISABLED' WHERE username='test-admin'");
        http.perform(get("/api/v1/me").header("Authorization", admin)).andExpect(status().isUnauthorized());
    }

    @Test
    @Transactional
    void idempotencyIsScopedByActorAndPayload() {
        long actor = account("one", "USER");
        long other = account("two", "USER");
        UUID key = UUID.randomUUID();
        String path = "POST /orders";
        var command = Map.of("vehicleId", "101");
        var saved = new Result("1", "PENDING");
        assertEquals(saved, retries.execute(actor, path, key, command, () -> saved));
        assertEquals(saved, retries.execute(actor, path, key, command, () -> fail("重复执行")));
        assertEquals("2", retries.execute(other, path, key, command, () -> new Result("2", "PENDING")).resourceId());
        var error = assertThrows(ResponseStatusException.class,
                () -> retries.execute(actor, path, key, Map.of("vehicleId", "102"), () -> fail("内容不同")));
        assertEquals("KEY_REUSED", error.getReason());
    }

    @Test
    void orderAndWorkflowRollBackTogether() {
        String ref = UUID.randomUUID().toString().replace("-", "");
        tx.executeWithoutResult(transaction -> {
            var userId = account(ref, "ADMIN");
            db.update("""
                    INSERT INTO vehicle (plate_no,brand,model,category,seats,daily_price,status)
                    VALUES (?, '测试', 'S7','SUV',5,300,'LISTED')
                    """, ref.substring(0, 16));
            db.update("INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id) VALUES (9001,1.2,'[]',?)", userId);
            repository.createDeployment().addString("probe.bpmn20.xml", """
                    <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" targetNamespace="urn:driveflow:test">
                      <process id="rollbackProbe" isExecutable="true">
                        <startEvent id="start"/>
                        <sequenceFlow id="a" sourceRef="start" targetRef="review"/>
                        <userTask id="review" name="review"/>
                        <sequenceFlow id="b" sourceRef="review" targetRef="end"/>
                        <endEvent id="end"/>
                      </process>
                    </definitions>
                    """).deploy();
            var instance = runtime.startProcessInstanceByKey("rollbackProbe", ref);
            db.update("""
                    INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                                             process_id,vehicle_snapshot,quote_snapshot,rent_amount)
                    SELECT ?,?,v.id,p.id,'2027-01-04','2027-01-11','PENDING',?,JSON_OBJECT(),JSON_OBJECT(),1998
                    FROM vehicle v JOIN pricing_version p ON p.version_no=9001 WHERE v.plate_no=?
                    """, ref, userId, instance.getId(), ref.substring(0, 16));
            assertEquals(1L, tasks.createTaskQuery().processInstanceBusinessKey(ref).count());
            assertEquals(1, orderCount(ref));
            transaction.setRollbackOnly();
        });
        assertEquals(0L, tasks.createTaskQuery().processInstanceBusinessKey(ref).count());
        assertEquals(0L, runtime.createProcessInstanceQuery().processInstanceBusinessKey(ref).count());
        assertEquals(0, orderCount(ref));
    }

    private int orderCount(String ref) {
        return db.queryForObject("SELECT COUNT(*) FROM rental_order WHERE order_no=?", Integer.class, ref);
    }
}
