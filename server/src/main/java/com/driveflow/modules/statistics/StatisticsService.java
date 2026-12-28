package com.driveflow.modules.statistics;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 经营统计：只读聚合订单、交接与结算记录，不修改业务表。
 * 收入按入账日，出租率按车日去重，热门车型按出车时车型快照分组。
 */
@Service
public class StatisticsService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcClient db;
    private final Clock clock;

    public StatisticsService(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public record Day(LocalDate date, String amount) {}
    public record Rank(String model, int count) {}
    public record Stats(List<Day> revenueByDay, BigDecimal utilization, List<Rank> popularModels,
                        Instant asOf, int rentingCount) {}

    public Stats stats(LocalDate start, LocalDate end) {
        LocalDate endExclusive = end.plusDays(1);
        return new Stats(revenueByDay(start, endExclusive), utilization(start, endExclusive),
                popularModels(start, endExclusive), clock.instant(), rentingCount());
    }

    private List<Day> revenueByDay(LocalDate start, LocalDate endExclusive) {
        return db.sql("""
                SELECT DATE(paid_at) AS day, SUM(paid_amount) AS total
                  FROM settlement
                 WHERE paid_at >= ? AND paid_at < ?
                 GROUP BY DATE(paid_at)
                """).params(start.atStartOfDay(ZONE), endExclusive.atStartOfDay(ZONE))
                .query((rs, n) -> new Day(rs.getDate("day").toLocalDate(),
                        rs.getBigDecimal("total").setScale(2, RoundingMode.HALF_UP).toPlainString()))
                .list();
    }

    private List<Rank> popularModels(LocalDate start, LocalDate endExclusive) {
        return db.sql("""
                SELECT h.model_snapshot AS model, COUNT(*) AS c
                  FROM handover h JOIN rental_order o ON o.id = h.order_id
                 WHERE h.kind = 'OUT' AND h.occurred_at >= ? AND h.occurred_at < ?
                 GROUP BY h.model_snapshot
                 ORDER BY c DESC, h.model_snapshot ASC
                """).params(start.atStartOfDay(ZONE), endExclusive.atStartOfDay(ZONE))
                .query((rs, n) -> new Rank(rs.getString("model"), rs.getInt("c"))).list();
    }

    private int rentingCount() {
        return db.sql("SELECT COUNT(*) FROM rental_order WHERE status = 'RENTING'")
                .query(Integer.class).single();
    }

    private BigDecimal utilization(LocalDate start, LocalDate endExclusive) {
        record Interval(long vehicleId, String status, LocalDate from, LocalDate to) {}
        record Handover(long orderId, String kind, LocalDate date, long vehicleId) {}

        List<Interval> intervals = db.sql("""
                SELECT vehicle_id, status, valid_from, valid_to FROM vehicle_status_history
                """).query((rs, n) -> new Interval(rs.getLong("vehicle_id"), rs.getString("status"),
                        toLocalDate(rs.getTimestamp("valid_from")),
                        rs.getTimestamp("valid_to") == null ? null : toLocalDate(rs.getTimestamp("valid_to"))))
                .list();
        List<Handover> handovers = db.sql("""
                SELECT h.order_id, h.kind, h.occurred_at, o.vehicle_id
                  FROM handover h JOIN rental_order o ON o.id = h.order_id
                """).query((rs, n) -> new Handover(rs.getLong("order_id"), rs.getString("kind"),
                        toLocalDate(rs.getTimestamp("occurred_at")), rs.getLong("vehicle_id"))).list();

        Map<Long, List<Handover>> byOrder = new TreeMap<>();
        for (Handover h : handovers) {
            byOrder.computeIfAbsent(h.orderId(), k -> new ArrayList<>()).add(h);
        }
        Set<String> rentedDays = new HashSet<>();
        Set<String> operableDays = new HashSet<>();

        for (LocalDate day = start; day.isBefore(endExclusive); day = day.plusDays(1)) {
            for (Interval interval : intervals) {
                boolean covers = !day.isBefore(interval.from()) && (interval.to() == null || day.isBefore(interval.to()));
                if (covers && "LISTED".equals(interval.status())) {
                    operableDays.add(interval.vehicleId() + "@" + day);
                }
            }
            for (Map.Entry<Long, List<Handover>> entry : byOrder.entrySet()) {
                LocalDate out = entry.getValue().stream().filter(h -> h.kind().equals("OUT"))
                        .map(Handover::date).findFirst().orElse(null);
                LocalDate in = entry.getValue().stream().filter(h -> h.kind().equals("IN"))
                        .map(Handover::date).findFirst().orElse(null);
                if (out == null) continue;
                LocalDate rentedUntil = in == null ? LocalDate.now(clock) : in.minusDays(1);
                if (!day.isBefore(out) && !day.isAfter(rentedUntil)) {
                    long vehicleId = entry.getValue().get(0).vehicleId();
                    rentedDays.add(vehicleId + "@" + day);
                }
            }
        }

        return utilization(rentedDays.size(), operableDays.size());
    }

    // 出租率 = 出租车日 / 可运营车日，按车辆与日期去重；分母为零返回 null。
    static BigDecimal utilization(long rentedDays, long operableDays) {
        if (operableDays == 0) return null;
        return BigDecimal.valueOf(rentedDays).divide(BigDecimal.valueOf(operableDays), 4, RoundingMode.HALF_UP);
    }

    private static LocalDate toLocalDate(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : Instant.ofEpochMilli(timestamp.getTime()).atZone(ZONE).toLocalDate();
    }
}
