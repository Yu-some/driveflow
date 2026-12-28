package com.driveflow.modules.message;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 站内信写入入口，供订单、审批、交接等业务在各自事务内调用。
 * 以 (recipient_id, event_id) 唯一去重；重复调用不会新增消息，也不会重复推送。
 * 推送登记在事务提交之后执行，回滚时既无消息也无提示。
 */
@Service
public class OrderNotifications {
    private final JdbcClient db;
    private final MessagePushService push;

    public OrderNotifications(JdbcClient db, MessagePushService push) {
        this.db = db;
        this.push = push;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(long recipientId, long eventId, String content) {
        if (content == null || content.isBlank() || content.length() > 500) {
            throw new IllegalArgumentException("站内信内容须为 1 至 500 字");
        }
        int inserted = db.sql("INSERT IGNORE INTO notification(recipient_id,event_id,content) VALUES (?,?,?)")
                .params(recipientId, eventId, content).update();
        if (inserted > 0) push.afterCommit(recipientId);
    }
}
