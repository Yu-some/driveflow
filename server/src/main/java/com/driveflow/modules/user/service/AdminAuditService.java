package com.driveflow.modules.user.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * E01 管理审计。只记录脱敏后的业务摘要，禁止写入密码、令牌、完整联系电话等凭据或个人敏感信息。
 * 与调用方共用当前事务：业务回滚时审计也一起回滚。
 */
@Service
public class AdminAuditService {
    private final JdbcClient db;
    private final ObjectMapper json;

    public AdminAuditService(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public void record(long actorId, String action, String targetType, long targetId, Object summary) {
        String requestId = MDC.get("requestId");
        if (requestId == null || requestId.isBlank()) requestId = "internal";
        try {
            db.sql("""
                    INSERT INTO admin_audit(actor_id, action, target_type, target_id, summary, request_id)
                    VALUES (?,?,?,?,?,?)
                    """)
                    .params(actorId, action, targetType, targetId, json.writeValueAsString(summary), requestId)
                    .update();
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法写入管理审计摘要", ex);
        }
    }
}
