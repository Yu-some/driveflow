package com.driveflow.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class IdempotencyService {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public IdempotencyService(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public interface Resource { String resourceId(); }
    public record Result(String resourceId, String status) implements Resource {}

    // The caller must authorize the actor and resource even when replaying an earlier result.
    @Transactional
    public Result execute(long actorId, String route, UUID key, Object command, Supplier<Result> operation) {
        return execute(actorId, route, key, command, Result.class, operation);
    }

    @Transactional
    public <T extends Resource> T execute(long actorId, String route, UUID key, Object command,
                                          Class<T> type, Supplier<T> operation) {
        try {
            byte[] body = json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsBytes(command);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            // The unique key serializes concurrent submissions until the winning transaction commits.
            db.update("""
                    INSERT INTO idempotency_record(actor_id, route, request_key, body_digest, result_ref, response_data)
                    VALUES (?,?,?,?,'',JSON_OBJECT()) ON DUPLICATE KEY UPDATE id=id
                    """, actorId, route, key.toString(), digest);
            var saved = db.queryForMap("""
                    SELECT id, body_digest, result_ref, response_data FROM idempotency_record
                    WHERE actor_id=? AND route=? AND request_key=? FOR UPDATE
                    """, actorId, route, key.toString());
            if (!digest.equals(saved.get("body_digest"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "KEY_REUSED");
            }
            if (!saved.get("result_ref").equals("")) {
                return json.readValue(saved.get("response_data").toString(), type);
            }
            T result = operation.get();
            if (result.resourceId() == null || result.resourceId().isBlank()) {
                throw new IllegalStateException("缺少幂等响应的资源标识");
            }
            db.update("UPDATE idempotency_record SET result_ref=?,response_data=? WHERE id=?",
                    result.resourceId(), json.writeValueAsString(result), saved.get("id"));
            return result;
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法记录幂等操作", ex);
        }
    }
}
