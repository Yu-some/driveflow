package com.driveflow.modules.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.LongConsumer;

@Component
@EnableScheduling
public class OrderExpiry {
    private static final Logger LOG = LoggerFactory.getLogger(OrderExpiry.class);
    private final JdbcClient db;
    private final Availability availability;
    private final OrderService orders;
    private final ReturnAppointments returns;

    public OrderExpiry(JdbcClient db, Availability availability, OrderService orders, ReturnAppointments returns) {
        this.db = db;
        this.availability = availability;
        this.orders = orders;
        this.returns = returns;
    }

    @Scheduled(fixedDelay = 60000)
    public void scan() {
        scan(null, null);
        db.sql("DELETE FROM order_change_quote WHERE valid_until<=? ORDER BY valid_until LIMIT 1000")
                .param(java.sql.Timestamp.from(availability.now())).update();
        var time = availability.localTime();
        var ids = db.sql("""
                SELECT order_id FROM return_appointment WHERE status IN ('PENDING','APPROVED')
                  AND (appointment_date<:day OR (appointment_date=:day AND start_hour<:hour))
                ORDER BY order_id
                """).param("day", time.toLocalDate()).param("hour", time.getHour())
                .query(Long.class).list();
        expireEach(ids, "return appointment", returns::expire);
    }

    void scan(Long owner, Long id) {
        var ids = db.sql("""
                SELECT id FROM rental_order WHERE status IN ('PENDING','APPROVED')
                AND ((start_at IS NULL AND start_date < :today)
                  OR (start_at IS NOT NULL AND :now >= LEAST(DATE_ADD(start_at, INTERVAL 2 HOUR), end_at)))
                AND (:owner IS NULL OR user_id=:owner) AND (:id IS NULL OR id=:id)
                ORDER BY id
                """).param("today", availability.today())
                .param("now", java.sql.Timestamp.from(availability.now()))
                .param("owner", owner).param("id", id)
                .query(Long.class).list();
        expireEach(ids, "rental order", orders::expire);
    }

    // Each service invocation owns its transaction, so a rollback leaves that item eligible for the next scan.
    private void expireEach(List<Long> ids, String kind, LongConsumer expire) {
        for (long id : ids) {
            try {
                expire.accept(id);
            } catch (RuntimeException failure) {
                LOG.warn("Failed to expire {} for order {}", kind, id, failure);
            }
        }
    }
}
