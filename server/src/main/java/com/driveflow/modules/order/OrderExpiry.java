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
        var time = availability.localTime();
        db.sql("""
                SELECT order_id FROM return_appointment WHERE status IN ('PENDING','APPROVED')
                  AND (appointment_date<:day OR (appointment_date=:day AND start_hour<:hour))
                """).param("day", time.toLocalDate()).param("hour", time.getHour())
                .query(Long.class).list().forEach(returns::expire);
    }

    void scan(Long owner, Long id) {
        db.sql("""
                SELECT id FROM rental_order WHERE status IN ('PENDING','APPROVED') AND start_date < :today
                AND (:owner IS NULL OR user_id=:owner) AND (:id IS NULL OR id=:id)
                """).param("today", availability.today()).param("owner", owner).param("id", id)
                .query(Long.class).list().forEach(orders::expire);
    }
}
