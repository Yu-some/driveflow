package com.driveflow.modules.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
public class OrderExpiry {
    private final JdbcClient db;
    private final Availability availability;
    private final OrderService orders;

    public OrderExpiry(JdbcClient db, Availability availability, OrderService orders) {
        this.db = db;
        this.availability = availability;
        this.orders = orders;
    }

    @Scheduled(fixedDelay = 60000)
    public void scan() {
        scan(null, null);
    }

    void scan(Long owner, Long id) {
        db.sql("""
                SELECT id FROM rental_order WHERE status IN ('PENDING','APPROVED') AND start_date < :today
                AND (:owner IS NULL OR user_id=:owner) AND (:id IS NULL OR id=:id)
                """).param("today", availability.today()).param("owner", owner).param("id", id)
                .query(Long.class).list().forEach(orders::expire);
    }
}
