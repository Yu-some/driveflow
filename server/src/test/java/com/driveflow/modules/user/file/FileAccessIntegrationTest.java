package com.driveflow.modules.user.file;

import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileData.Uploaded;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** T01、T08、NFR07：上传边界、真实类型、公开/私有读取与回滚文件清理。 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {
        "DB_NAME=driveflow_test", "driveflow.demo-enabled=false", "driveflow.file-storage-dir=target/test-files"
})
@AutoConfigureMockMvc
class FileAccessIntegrationTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired FileStorageService files;
    @Autowired TransactionTemplate tx;

    final String tag = "f-" + UUID.randomUUID().toString().substring(0, 8);
    final List<Long> accounts = new ArrayList<>();
    final List<Long> fileIds = new ArrayList<>();
    final Path storage = Path.of("target/test-files").toAbsolutePath().normalize();
    UserView admin, driver, other;
    Long vehicleId, pricingId, orderId;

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
        driver = account("driver", "USER");
        other = account("other", "USER");
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                VALUES (?, '测试品牌', '测试车型', 'SUV', 5, 300, 'LISTED')
                """, tag);
        vehicleId = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, tag);
        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[]',? FROM pricing_version
                """, Long.parseLong(admin.id()));
        pricingId = db.queryForObject(
                "SELECT id FROM pricing_version WHERE publisher_id=? ORDER BY id DESC LIMIT 1",
                Long.class, Long.parseLong(admin.id()));
        db.update("""
                INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                                         vehicle_snapshot,quote_snapshot,rent_amount)
                VALUES (?,?,?,?,'2027-01-04','2027-01-11','APPROVED',JSON_OBJECT('model','测试车型'),JSON_OBJECT('total','1998.00'),1998)
                """, tag, Long.parseLong(driver.id()), vehicleId, pricingId);
        orderId = db.queryForObject("SELECT id FROM rental_order WHERE order_no=?", Long.class, tag);
    }

    @AfterEach
    void cleanup() {
        for (Long fileId : fileIds) {
            List<String> keys = db.queryForList("SELECT storage_key FROM file_asset WHERE id=?", String.class, fileId);
            for (String key : keys) {
                try {
                    Files.deleteIfExists(storage.resolve(key).normalize());
                } catch (Exception ignored) {
                    // 测试清理失败不掩盖断言结果；临时目录位于被忽略的 target 下。
                }
            }
            db.update("DELETE FROM handover_photo WHERE file_id=?", fileId);
            db.update("DELETE FROM admin_audit WHERE target_type='FILE' AND target_id=?", fileId);
            db.update("DELETE FROM file_asset WHERE id=?", fileId);
        }
        if (orderId != null) {
            db.update("DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id WHERE h.order_id=?", orderId);
            db.update("DELETE FROM handover WHERE order_id=?", orderId);
            db.update("DELETE FROM rental_order WHERE id=?", orderId);
        }
        if (pricingId != null) db.update("DELETE FROM pricing_version WHERE id=?", pricingId);
        if (vehicleId != null) db.update("DELETE FROM vehicle WHERE id=?", vehicleId);
        for (Long account : accounts) {
            db.update("DELETE FROM admin_audit WHERE actor_id=? OR (target_type='USER' AND target_id=?)", account, account);
            db.update("DELETE FROM idempotency_record WHERE actor_id=?", account);
            db.update("DELETE FROM user_account WHERE id=?", account);
        }
    }

    private RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    private static byte[] image(String format, int size) throws Exception {
        BufferedImage picture = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(picture, format, out));
        byte[] original = out.toByteArray();
        if (size == 0) return original;
        assertTrue(original.length <= size);
        return Arrays.copyOf(original, size);
    }

    private long upload(UserView actor, String scope, String filename, byte[] bytes) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "image/png", bytes);
        MvcResult result = http.perform(multipart("/api/v1/files").file(file)
                        .param("scope", scope).with(as(actor)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsByteArray()).get("data");
        long id = Long.parseLong(data.get("id").asText());
        fileIds.add(id);
        return id;
    }

    private void expectFileError(UserView actor, String scope, byte[] bytes, String filename, int status, String code)
            throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "image/png", bytes);
        var request = multipart("/api/v1/files").file(file).param("scope", scope);
        if (actor != null) request.with(as(actor));
        http.perform(request).andExpect(status().is(status))
                .andExpect(jsonPath("$.code").value(code));
    }

    private long storedFiles() throws Exception {
        if (!Files.isDirectory(storage)) return 0;
        try (var entries = Files.list(storage)) {
            return entries.count();
        }
    }

    @Test
    void uploadValidatesRealTypeAndSizeAndServesVehicleImages() throws Exception {
        prepareData();
        byte[] png = image("png", 0);
        long publicId = upload(admin, "VEHICLE", "../../虚构车辆.png", png);
        Map<String, Object> row = db.queryForMap(
                "SELECT uploader_id, storage_key, mime_type, byte_size, scope FROM file_asset WHERE id=?", publicId);
        assertEquals(Long.parseLong(admin.id()), ((Number) row.get("uploader_id")).longValue());
        assertEquals("image/png", row.get("mime_type"));
        assertEquals("VEHICLE", row.get("scope"));
        assertEquals(png.length, ((Number) row.get("byte_size")).intValue());
        String key = String.valueOf(row.get("storage_key"));
        assertTrue(key.matches("[0-9a-f]{32}\\.png"));
        assertTrue(Files.isRegularFile(storage.resolve(key)));

        Map<String, Object> audit = db.queryForMap(
                """
                SELECT JSON_UNQUOTE(JSON_EXTRACT(summary,'$.originalName')) AS original_name, summary
                FROM admin_audit WHERE action='FILE_UPLOAD' AND target_type='FILE' AND target_id=?
                """,
                publicId);
        String summary = String.valueOf(audit.get("summary"));
        assertEquals("虚构车辆.png", audit.get("original_name"));
        assertFalse(summary.contains(key));
        assertFalse(summary.contains(storage.toString()));

        MvcResult served = http.perform(get("/api/v1/files/" + publicId))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.IMAGE_PNG_VALUE))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("public")))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("file-" + publicId + ".png")))
                .andReturn();
        assertArrayEquals(png, served.getResponse().getContentAsByteArray());
        http.perform(get("/api/v1/files/" + publicId).with(as(other))).andExpect(status().isOk());
        http.perform(get("/api/v1/files/" + publicId).with(as(driver))).andExpect(status().isOk());

        byte[] jpeg = image("jpg", 0);
        long jpegId = upload(admin, "VEHICLE", "car.jpg", jpeg);
        assertEquals("image/jpeg", db.queryForObject("SELECT mime_type FROM file_asset WHERE id=?", String.class, jpegId));
        http.perform(get("/api/v1/files/" + jpegId)).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.IMAGE_JPEG_VALUE));

        // 空文件、伪装后缀、非法用途、普通用户上传、未登录上传均拒绝。
        expectFileError(admin, "VEHICLE", new byte[0], "empty.png", 400, "EMPTY_FILE");
        expectFileError(admin, "VEHICLE", "not-an-image".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "fake.png", 400, "INVALID_FILE_TYPE");
        expectFileError(admin, "AVATAR", png, "car.png", 400, "INVALID_SCOPE");
        expectFileError(driver, "VEHICLE", png, "car.png", 403, "FORBIDDEN");
        expectFileError(null, "VEHICLE", png, "car.png", 401, "UNAUTHORIZED");
        MockMultipartFile file = new MockMultipartFile("file", "car.png", "image/png", png);
        http.perform(multipart("/api/v1/files").file(file).with(as(admin)))
                .andExpect(status().isBadRequest());

        // 5 MiB 是闭区间上界，超过一个字节返回 413。
        byte[] max = image("png", 5 * 1024 * 1024);
        long maxId = upload(admin, "VEHICLE", "max.png", max);
        assertEquals(5 * 1024 * 1024,
                db.queryForObject("SELECT byte_size FROM file_asset WHERE id=?", Integer.class, maxId));
        byte[] tooLarge = image("png", 5 * 1024 * 1024 + 1);
        expectFileError(admin, "VEHICLE", tooLarge, "too-large.png", 413, "FILE_TOO_LARGE");
        assertEquals(3, fileIds.size());
    }

    @Test
    void handoverPhotosRequireOwnershipAndRollbackRemovesStoredFile() throws Exception {
        prepareData();
        byte[] png = image("png", 0);
        long privateId = upload(admin, "HANDOVER", "evidence.png", png);
        http.perform(get("/api/v1/files/" + privateId)).andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/files/" + privateId).with(as(admin))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        http.perform(get("/api/v1/files/" + privateId).with(as(driver))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FILE_NOT_FOUND"));
        // 即使上传者不是管理员，也不能仅凭上传关系读取未关联的私有凭证。
        http.perform(get("/api/v1/files/" + privateId).with(as(other))).andExpect(status().isNotFound());

        db.update("""
                INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot)
                VALUES (?,'OUT',?,CURRENT_TIMESTAMP(3),1000,'虚构验车记录','测试车型')
                """, orderId, Long.parseLong(admin.id()));
        Long handoverId = db.queryForObject("SELECT id FROM handover WHERE order_id=? AND kind='OUT'", Long.class, orderId);
        db.update("INSERT INTO handover_photo(handover_id,file_id) VALUES (?,?)", handoverId, privateId);

        MvcResult owned = http.perform(get("/api/v1/files/" + privateId).with(as(driver)))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.IMAGE_PNG_VALUE))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andReturn();
        assertArrayEquals(png, owned.getResponse().getContentAsByteArray());
        http.perform(get("/api/v1/files/" + privateId).with(as(other))).andExpect(status().isNotFound());
        http.perform(get("/api/v1/files/" + privateId).with(as(admin))).andExpect(status().isOk());

        long before = storedFiles();
        AtomicReference<Uploaded> uploaded = new AtomicReference<>();
        tx.executeWithoutResult(status -> {
            Uploaded value = files.upload(admin, "VEHICLE",
                    new MockMultipartFile("file", "rollback.png", "image/png", png));
            uploaded.set(value);
            fileIds.add(value.id());
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM file_asset WHERE id=?", Integer.class, value.id()));
            status.setRollbackOnly();
        });
        assertNotNull(uploaded.get());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM file_asset WHERE id=?", Integer.class, uploaded.get().id()));
        assertEquals(before, storedFiles(), "回滚后不应残留已落盘的文件");
        assertEquals(0, db.queryForObject(
                "SELECT COUNT(*) FROM admin_audit WHERE target_type='FILE' AND target_id=?",
                Integer.class, uploaded.get().id()));
    }
}
