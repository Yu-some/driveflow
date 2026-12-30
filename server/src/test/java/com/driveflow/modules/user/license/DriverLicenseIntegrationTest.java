package com.driveflow.modules.user.license;

import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.license.DriverLicenseData.Eligibility;
import com.driveflow.modules.user.service.SessionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** C1：虚构证件私有上传、总部人工审核、有效期/准驾车型校验与模拟免押资格。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {
        "DB_NAME=driveflow_test", "driveflow.demo-enabled=false",
        "driveflow.file-storage-dir=target/license-test-files"
})
@AutoConfigureMockMvc
class DriverLicenseIntegrationTest {
    static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=");

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @Autowired SessionService sessions;
    @Autowired DriverLicenseService licenses;
    final String tag = "lic-" + UUID.randomUUID().toString().substring(0, 8);
    final String password = "only-a-license-fixture";
    final Path storage = Path.of("target/license-test-files").toAbsolutePath().normalize();
    final List<Long> accounts = new ArrayList<>();
    final List<Long> files = new ArrayList<>();
    UserView headquarters, branch, driver, other;
    final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

    private UserView account(String suffix, String role, Long storeId) {
        String name = tag + "-" + suffix;
        db.update("""
                INSERT INTO user_account(username,password_hash,nickname,role,status,store_id)
                VALUES (?,?,?,?,'ACTIVE',?)
                """, name, passwords.encode(password), name, role, storeId);
        long id = db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
        accounts.add(id);
        return new UserView(String.valueOf(id), name, name, null, role, "ACTIVE", storeId);
    }

    private String token(UserView actor) {
        return sessions.login(actor.username(), password).accessToken();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private long upload(String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test-license-sample.png", "image/png", TINY_PNG);
        MvcResult result = http.perform(multipart("/api/v1/me/driver-license/files").file(file)
                .header("Authorization", bearer(token))).andReturn();
        assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        long id = Long.parseLong(body(result).at("/data/id").asText());
        files.add(id);
        return id;
    }

    private MvcResult submit(String token, long front, long back, String idNo, String licenseNo,
                             String licenseClass, LocalDate validUntil) throws Exception {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("verifiedName", "测试驾驶员甲");
        input.put("idNumber", idNo);
        input.put("licenseNo", licenseNo);
        input.put("licenseClass", licenseClass);
        input.put("validFrom", today.minusDays(1).toString());
        input.put("validUntil", validUntil.toString());
        input.put("frontFileId", String.valueOf(front));
        input.put("backFileId", String.valueOf(back));
        return http.perform(post("/api/v1/me/driver-license/submissions").header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(input))).andReturn();
    }

    private MvcResult review(String token, long submission, boolean approve, String reason, boolean depositFree)
            throws Exception {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("approve", approve);
        input.put("reason", reason);
        input.put("depositFreeEligible", depositFree);
        return http.perform(post("/api/v1/admin/driver-license-submissions/" + submission + "/decision")
                .header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(input))).andReturn();
    }

    @BeforeEach
    void setup() {
        headquarters = account("hq", "ADMIN", null);
        branch = account("branch", "ADMIN", 1L);
        driver = account("driver", "USER", null);
        other = account("other", "USER", null);
    }

    @AfterEach
    void cleanup() {
        for (long account : accounts) {
            db.update("DELETE FROM driver_license WHERE user_id=? OR verified_by=?", account, account);
            db.update("DELETE FROM driver_license_submission WHERE user_id=? OR reviewed_by=?", account, account);
        }
        for (long file : files) {
            for (String key : db.queryForList("SELECT storage_key FROM file_asset WHERE id=?", String.class, file)) {
                try {
                    Files.deleteIfExists(storage.resolve(key).normalize());
                } catch (Exception ignored) {
                    // 隔离测试文件位于 target。
                }
            }
            db.update("DELETE FROM admin_audit WHERE target_type='FILE' AND target_id=?", file);
            db.update("DELETE FROM file_asset WHERE id=?", file);
        }
        for (long account : accounts) {
            db.update("DELETE FROM admin_audit WHERE actor_id=? OR (target_type='USER' AND target_id=?)", account, account);
            db.update("DELETE FROM idempotency_record WHERE actor_id=?", account);
        }
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "-%");
    }

    @Test
    void privateUploadReviewAndEligibilityFlow() throws Exception {
        String driverToken = token(driver), otherToken = token(other), hqToken = token(headquarters);
        String branchToken = token(branch);
        MvcResult initial = http.perform(get("/api/v1/me/driver-license").header("Authorization", bearer(driverToken)))
                .andReturn();
        assertEquals(200, initial.getResponse().getStatus());
        assertEquals("MISSING", body(initial).at("/data/status").asText());
        assertFalse(body(initial).at("/data/eligibleNow").asBoolean());

        assertEquals(401, http.perform(get("/api/v1/me/driver-license")).andReturn().getResponse().getStatus());
        assertEquals(403, http.perform(multipart("/api/v1/me/driver-license/files")
                .file(new MockMultipartFile("file", "admin.png", "image/png", TINY_PNG))
                .header("Authorization", bearer(hqToken))).andReturn().getResponse().getStatus());
        long front = upload(driverToken), back = upload(driverToken);
        assertEquals(200, http.perform(get("/api/v1/files/" + front).header("Authorization", bearer(driverToken)))
                .andReturn().getResponse().getStatus());
        assertEquals(200, http.perform(get("/api/v1/files/" + front).header("Authorization", bearer(hqToken)))
                .andReturn().getResponse().getStatus());
        assertEquals(404, http.perform(get("/api/v1/files/" + front).header("Authorization", bearer(otherToken)))
                .andReturn().getResponse().getStatus());
        assertEquals(404, http.perform(get("/api/v1/files/" + front).header("Authorization", bearer(branchToken)))
                .andReturn().getResponse().getStatus());

        assertEquals(400, submit(driverToken, front, back, "TEST-ID-00000001", "TEST-DL-000001",
                "B1", today.plusYears(1)).getResponse().getStatus());
        assertEquals(400, submit(driverToken, front, back, "TEST-ID-00000001", "TEST-DL-000001",
                "C1", today.minusDays(1)).getResponse().getStatus());
        MvcResult submitted = submit(driverToken, front, back, "TEST-ID-00000001", "TEST-DL-000001",
                "C1", today.plusYears(1));
        assertEquals(201, submitted.getResponse().getStatus(), submitted.getResponse().getContentAsString());
        String raw = submitted.getResponse().getContentAsString();
        assertFalse(raw.contains("TEST-ID-00000001"));
        assertFalse(raw.contains("TEST-DL-000001"));
        JsonNode pending = body(submitted).get("data");
        long id = pending.get("id").asLong();
        assertEquals("PENDING_REVIEW", pending.get("status").asText());
        assertEquals("PENDING_REVIEW", body(http.perform(get("/api/v1/me/driver-license")
                .header("Authorization", bearer(driverToken))).andReturn()).at("/data/status").asText());

        assertEquals(403, http.perform(get("/api/v1/admin/driver-license-submissions")
                .header("Authorization", bearer(branchToken))).andReturn().getResponse().getStatus());
        assertEquals(403, review(branchToken, id, true, null, true).getResponse().getStatus());
        assertEquals(403, review(driverToken, id, true, null, true).getResponse().getStatus());
        MvcResult list = http.perform(get("/api/v1/admin/driver-license-submissions")
                .param("status", "PENDING_REVIEW").param("size", "100")
                .header("Authorization", bearer(hqToken))).andReturn();
        assertEquals(200, list.getResponse().getStatus());
        boolean found = false;
        for (JsonNode item : body(list).at("/data/items")) if (item.get("id").asLong() == id) found = true;
        assertTrue(found);

        MvcResult approved = review(hqToken, id, true, null, true);
        assertEquals(200, approved.getResponse().getStatus(), approved.getResponse().getContentAsString());
        assertEquals("APPROVED", body(approved).at("/data/status").asText());
        Map<String, Object> stored = db.queryForMap("SELECT * FROM driver_license WHERE user_id=?",
                Long.parseLong(driver.id()));
        assertEquals("C1", stored.get("license_class"));
        assertEquals("TEST-DL-000001".length(), String.valueOf(stored.get("license_no_masked")).length());
        assertTrue(String.valueOf(stored.get("license_no_masked")).contains("*"));
        assertFalse(String.valueOf(stored).contains("TEST-DL-000001"));
        assertFalse(String.valueOf(stored).contains("TEST-ID-00000001"));
        assertEquals("DRIVER_LICENSE_APPROVED", db.queryForObject(
                "SELECT action FROM admin_audit WHERE target_type='USER' AND target_id=? ORDER BY id DESC LIMIT 1",
                String.class, Long.parseLong(driver.id())));

        MvcResult verified = http.perform(get("/api/v1/me/driver-license")
                .header("Authorization", bearer(driverToken))).andReturn();
        JsonNode verifiedData = body(verified).get("data");
        assertEquals("VERIFIED", verifiedData.get("status").asText());
        assertTrue(verifiedData.get("eligibleNow").asBoolean());
        assertTrue(verifiedData.get("depositFreeEligible").asBoolean());
        assertEquals("C1", verifiedData.at("/license/licenseClass").asText());
        assertFalse(verified.getResponse().getContentAsString().contains("TEST-DL-000001"));
        MvcResult briefs = http.perform(get("/api/v1/admin/driver-license-statuses")
                .param("userIds", driver.id() + "," + other.id())
                .header("Authorization", bearer(hqToken))).andReturn();
        assertEquals(200, briefs.getResponse().getStatus());
        JsonNode briefData = body(briefs).get("data");
        assertEquals(2, briefData.size());
        for (JsonNode item : briefData) {
            if (item.get("userId").asLong() == Long.parseLong(driver.id())) {
                assertEquals("VERIFIED", item.get("status").asText());
                assertTrue(item.get("eligibleNow").asBoolean());
                assertTrue(item.get("depositFreeEligible").asBoolean());
                assertEquals(today.plusYears(1).toString(), item.get("validUntil").asText());
            } else {
                assertEquals(Long.parseLong(other.id()), item.get("userId").asLong());
                assertEquals("MISSING", item.get("status").asText());
                assertFalse(item.get("eligibleNow").asBoolean());
            }
        }
        assertEquals(403, http.perform(get("/api/v1/admin/driver-license-statuses")
                .param("userIds", driver.id()).header("Authorization", bearer(branchToken)))
                .andReturn().getResponse().getStatus());

        LocalDate through = today.plusYears(1);
        Eligibility ok = licenses.eligibility(Long.parseLong(driver.id()), through, "C2");
        assertTrue(ok.eligible());
        assertTrue(ok.depositFreeEligible());
        assertEquals("C1", licenses.eligibility(Long.parseLong(driver.id()), through, "C1").licenseClass());
        Eligibility expired = licenses.eligibility(Long.parseLong(driver.id()), through.plusDays(1), "C2");
        assertEquals("LICENSE_EXPIRED", expired.status());
        ResponseStatusException denied = assertThrows(ResponseStatusException.class,
                () -> licenses.requireEligible(Long.parseLong(driver.id()), through.plusDays(1), "C2"));
        assertEquals("LICENSE_EXPIRED", denied.getReason());
        long driverId = Long.parseLong(driver.id());
        // 起止日期含首尾：恰好覆盖租期通过，晚一天生效或提前一天到期均拦截。
        db.update("UPDATE driver_license SET valid_from=?, valid_until=? WHERE user_id=?", today, through, driverId);
        assertTrue(licenses.eligibility(driverId, today, through, "C2").eligible());
        db.update("UPDATE driver_license SET valid_from=? WHERE user_id=?", today.plusDays(1), driverId);
        assertEquals("LICENSE_NOT_YET_VALID", licenses.eligibility(driverId, today, through, "C2").status());
        assertEquals("LICENSE_NOT_YET_VALID", assertThrows(ResponseStatusException.class,
                () -> licenses.requireEligible(driverId, today, through, "C2")).getReason());
        assertFalse(licenses.status(driver).eligibleNow());
        assertTrue(licenses.eligibility(driverId, today.plusDays(1), through, "C2").eligible());
        db.update("UPDATE driver_license SET valid_from=?, valid_until=? WHERE user_id=?",
                today, through.minusDays(1), driverId);
        assertEquals("LICENSE_EXPIRED", licenses.eligibility(driverId, today, through, "C2").status());
    }

    @Test
    void duplicateRejectResubmitAndClassMismatchRules() throws Exception {
        String driverToken = token(driver), otherToken = token(other), hqToken = token(headquarters);
        long f = upload(driverToken), b = upload(driverToken);
        // 他人不能引用别人的私有证件文件。
        assertEquals(400, submit(otherToken, f, b, "TEST-ID-OTHER-01", "TEST-DL-OTHER-01",
                "C1", today.plusYears(1)).getResponse().getStatus());
        long otherFront = upload(otherToken), otherBack = upload(otherToken);
        MvcResult first = submit(driverToken, f, b, "TEST-ID-C2-0001", "TEST-DL-C2-0001",
                "C2", today.plusYears(1));
        assertEquals(201, first.getResponse().getStatus());
        long firstId = body(first).at("/data/id").asLong();
        assertEquals(200, review(hqToken, firstId, true, null, false).getResponse().getStatus());
        String autoRequirement = DriverLicenseService.requiredClass("AUTO");
        assertEquals("C2", autoRequirement);
        assertEquals("C1", DriverLicenseService.requiredClass("MANUAL"));
        Eligibility c2Auto = licenses.eligibility(Long.parseLong(driver.id()), today.plusYears(1), autoRequirement);
        assertTrue(c2Auto.eligible());
        assertEquals("C2", c2Auto.licenseClass());
        assertFalse(c2Auto.depositFreeEligible());
        assertEquals("LICENSE_CLASS_MISMATCH", licenses.eligibility(Long.parseLong(driver.id()),
                today.plusYears(1), DriverLicenseService.requiredClass("MANUAL")).status());

        MvcResult duplicate = submit(otherToken, otherFront, otherBack, "TEST-ID-C2-0002", "TEST-DL-C2-0001",
                "C1", today.plusYears(1));
        assertEquals(409, duplicate.getResponse().getStatus());
        assertEquals("LICENSE_ALREADY_BOUND", body(duplicate).get("code").asText());
        MvcResult second = submit(otherToken, otherFront, otherBack, "TEST-ID-C1-0002", "TEST-DL-C1-0002",
                "C1", today.plusYears(1));
        assertEquals(201, second.getResponse().getStatus());
        long secondId = body(second).at("/data/id").asLong();
        MvcResult rejected = review(hqToken, secondId, false, "证件图片不清晰，请重新拍摄测试样证", false);
        assertEquals(200, rejected.getResponse().getStatus());
        assertEquals("REJECTED", body(rejected).at("/data/status").asText());
        JsonNode otherStatus = body(http.perform(get("/api/v1/me/driver-license")
                .header("Authorization", bearer(otherToken))).andReturn()).get("data");
        assertEquals("REJECTED", otherStatus.get("status").asText());
        assertTrue(otherStatus.at("/latestSubmission/rejectReason").asText().contains("不清晰"));
        assertEquals("LICENSE_REQUIRED", licenses.eligibility(Long.parseLong(other.id()), today.plusDays(1), "C1").status());

        long nextFront = upload(otherToken), nextBack = upload(otherToken);
        MvcResult resubmitted = submit(otherToken, nextFront, nextBack, "TEST-ID-C1-0002", "TEST-DL-C1-0002",
                "C1", today.plusYears(1));
        assertEquals(201, resubmitted.getResponse().getStatus());
        long thirdId = body(resubmitted).at("/data/id").asLong();
        assertEquals(200, review(hqToken, thirdId, true, null, false).getResponse().getStatus());
        Eligibility c2 = licenses.eligibility(Long.parseLong(driver.id()), today.plusYears(1), "C1");
        assertEquals("LICENSE_CLASS_MISMATCH", c2.status());
        assertFalse(c2.eligible());
        Eligibility c1 = licenses.eligibility(Long.parseLong(other.id()), today.plusYears(1), "C1");
        assertTrue(c1.eligible());
        assertFalse(c1.depositFreeEligible());

        db.update("UPDATE driver_license SET valid_until=? WHERE user_id=?", today.minusDays(1),
                Long.parseLong(driver.id()));
        assertEquals("EXPIRED", licenses.status(driver).status());
        assertEquals("LICENSE_EXPIRED", licenses.eligibility(Long.parseLong(driver.id()), today, "C2").status());
    }
}
