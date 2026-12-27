package com.driveflow.modules.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Set;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
public class Availability {
    private final JdbcClient db;
    private final Clock clock;

    public Availability(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai")));
    }

    public void validate(LocalDate start, LocalDate end) {
        if (start == null || end == null || start.isBefore(today()) || !end.isAfter(start)
                || end.isAfter(start.plusDays(90))) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
    }

    // B 的日历和下单使用同一查询。逾期未还将阻止所有新约。
    public Set<Long> occupied(Collection<Long> ids, LocalDate start, LocalDate end) {
        validate(start, end);
        if (ids.isEmpty()) return Set.of();
        return db.sql("""
                SELECT DISTINCT vehicle_id FROM rental_order
                WHERE vehicle_id IN (:ids) AND (
                  (status='RENTING' AND end_date < :today)
                  OR (start_date < :end AND end_date > :start AND
                      (status='RENTING' OR (status IN ('PENDING','APPROVED') AND start_date >= :today))))
                """).param("ids", ids).param("start", start).param("end", end).param("today", today())
                .query(Long.class).set();
    }
}
