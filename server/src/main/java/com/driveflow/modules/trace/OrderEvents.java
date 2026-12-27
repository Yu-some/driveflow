package com.driveflow.modules.trace;

import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class OrderEvents {
    private final JdbcClient db;

    public OrderEvents(JdbcClient db) {
        this.db = db;
    }

    // 调用方持有订单行锁，确保同单 seq 单调递增。
    @Transactional(propagation = Propagation.MANDATORY)
    public long append(long orderId, String action, String before, String after, Long actorId,
                       String role, String reason, String payload) {
        int seq = db.sql("SELECT COALESCE(MAX(seq),0)+1 FROM order_event WHERE order_id=?")
                .param(orderId).query(Integer.class).single();
        String requestId = MDC.get("requestId");
        db.sql("""
                INSERT INTO order_event(order_id,seq,action,before_status,after_status,actor_id,actor_role,
                                        reason,payload,request_id)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(orderId, seq, action, before, after, actorId, role, reason, payload,
                requestId == null ? UUID.randomUUID().toString() : requestId).update();
        return db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
    }
}
