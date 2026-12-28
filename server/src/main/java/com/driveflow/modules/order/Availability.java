package com.driveflow.modules.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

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
                || end.getYear() > 9999 || end.isAfter(start.plusDays(90))) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
    }

    // 下架或维保前，调用方已锁车。租期上限不能用作预约提前量上限。
    public boolean hasActiveOrders(long vehicleId) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM rental_order WHERE vehicle_id=? AND
                  (status='RENTING' OR (status IN ('PENDING','APPROVED') AND start_date>=?)))
                """).params(vehicleId, today()).query(Boolean.class).single();
    }

    // B 的日历和下单使用同一查询。逾期未还将阻止所有新约。
    public Set<Long> occupied(Collection<Long> ids, LocalDate start, LocalDate end) {
        return periods(ids, start, end).stream().map(Period::vehicleId).collect(Collectors.toSet());
    }

    public record Day(LocalDate date, boolean available) {}
    private record Period(long vehicleId, LocalDate startDate, LocalDate endDate, boolean overdue) {}

    public List<Day> calendar(long id, LocalDate start, LocalDate end) {
        var blocked = periods(List.of(id), start, end);
        return start.datesUntil(end).map(day -> new Day(day, blocked.stream().noneMatch(p ->
                p.overdue() || (!day.isBefore(p.startDate()) && day.isBefore(p.endDate()))))).toList();
    }

    private List<Period> periods(Collection<Long> ids, LocalDate start, LocalDate end) {
        validate(start, end);
        if (ids.isEmpty()) return List.of();
        return db.sql("""
                SELECT vehicle_id,start_date,end_date,(status='RENTING' AND end_date < :today) AS overdue
                FROM rental_order
                WHERE vehicle_id IN (:ids) AND (
                  (status='RENTING' AND end_date < :today)
                  OR (start_date < :end AND end_date > :start AND
                      (status='RENTING' OR (status IN ('PENDING','APPROVED') AND start_date >= :today))))
                """).param("ids", ids).param("start", start).param("end", end).param("today", today())
                .query(Period.class).list();
    }
}
