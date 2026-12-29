package com.driveflow.modules.message;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/** 每分钟扫描在租订单；首次执行延迟 5 分钟，避免测试上下文在刚启动时插入提醒事件。 */
@Component
public class OrderReminderJob {
    private static final Logger LOG = LoggerFactory.getLogger(OrderReminderJob.class);
    private final JdbcClient db;
    private final OrderReminderService reminders;

    public OrderReminderJob(JdbcClient db, OrderReminderService reminders) {
        this.db = db;
        this.reminders = reminders;
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 300000)
    public void scan() {
        List<Long> ids = db.sql("SELECT id FROM rental_order WHERE status='RENTING' ORDER BY id")
                .query(Long.class).list();
        for (long id : ids) {
            try {
                reminders.remindDue(id);
            } catch (RuntimeException failure) {
                LOG.warn("Failed to create reminder for order {}", id, failure);
            }
        }
    }
}
