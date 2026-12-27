package com.driveflow.modules.message;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderNotifications {
    private final JdbcClient db;

    public OrderNotifications(JdbcClient db) {
        this.db = db;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(long recipientId, long eventId, String content) {
        db.sql("INSERT INTO notification(recipient_id,event_id,content) VALUES (?,?,?)")
                .params(recipientId, eventId, content).update();
    }
}
