package com.driveflow.modules.statistics;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
    private static final ZoneOffset UTC = ZoneOffset.UTC;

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

    /** 按下单时间和取车门店归属，状态为查询时的当前状态。 */
    public record Bookings(int total, int pending, int approved, int rejected, int cancelled) {
        static final Bookings EMPTY = new Bookings(0, 0, 0, 0, 0);
        Bookings plus(Bookings other) {
            return new Bookings(total + other.total, pending + other.pending, approved + other.approved,
                    rejected + other.rejected, cancelled + other.cancelled);
        }
    }

    /** 单店台账：收入与结算单按还车店归属，在租单按订单约定还车店归属。 */
    public record StoreStat(long storeId, String storeName, String city, String revenue,
                            int settledCount, int rentingCount, int relocationCount, Bookings bookings) {}

    /** 分店台账汇总，合计行由各分店相加得到，故分店与总部可用同一份台账对上。 */
    public record StoreBoard(List<StoreStat> branches, String revenueTotal, int settledTotal,
                             int rentingTotal, int relocationTotal, Bookings bookings, Instant asOf) {}

    public Stats stats(LocalDate start, LocalDate end) {
        // 经营看板只统计已经发生的数据，用户选到未来日期时把查询范围裁剪到今天。
        LocalDate today = LocalDate.now(clock.withZone(ZONE));
        LocalDate cappedEnd = end.isAfter(today) ? today : end;
        LocalDate endExclusive = cappedEnd.plusDays(1);
        return new Stats(revenueByDay(start, endExclusive), utilization(start, endExclusive),
                popularModels(start, endExclusive), clock.instant(), rentingCount());
    }

    /**
     * 分店台账。storeId 非空时只返回该门店（门店管理员视角），为空时返回全部门店（总部视角）。
     * 下单和收款按所选区间汇总，在租为当前快照，合计行等于各分店相加，便于用台账人工复核。
     */
    public StoreBoard storeBoard(LocalDate start, LocalDate end, Long storeId) {
        LocalDate endExclusive = end.plusDays(1);
        record Settled(long storeId, BigDecimal total, int count, int relocation){}

        Map<Long, Bookings> orders = new TreeMap<>();
        db.sql("""
                SELECT pickup_store_id AS sid, COUNT(*) AS total,
                       SUM(status = 'PENDING') AS waiting, SUM(status = 'APPROVED') AS approved,
                       SUM(status = 'REJECTED') AS rejected, SUM(status = 'CANCELLED') AS cancelled
                  FROM rental_order
                 WHERE created_at >= :from AND created_at < :to AND (:store IS NULL OR pickup_store_id = :store)
                 GROUP BY pickup_store_id
                """).param("from", utcBoundary(start)).param("to", utcBoundary(endExclusive))
                .param("store", storeId)
                .query((rs, n) -> Map.entry(rs.getLong("sid"), new Bookings(rs.getInt("total"),
                        rs.getInt("waiting"), rs.getInt("approved"), rs.getInt("rejected"), rs.getInt("cancelled"))))
                .list().forEach(entry -> orders.put(entry.getKey(), entry.getValue()));

        Map<Long, Settled> settled = new TreeMap<>();
        db.sql("""
                SELECT o.return_store_id AS sid, SUM(s.paid_amount) AS total, COUNT(*) AS c,
                       SUM(CASE WHEN o.pickup_store_id<>o.return_store_id THEN 1 ELSE 0 END) AS moved
                  FROM settlement s JOIN rental_order o ON o.id = s.order_id
                 WHERE s.paid_at >= :from AND s.paid_at < :to AND (:store IS NULL OR o.return_store_id = :store)
                 GROUP BY o.return_store_id
                """).param("from", utcBoundary(start)).param("to", utcBoundary(endExclusive))
                .param("store", storeId)
                .query((rs, n) -> new Settled(rs.getLong("sid"), rs.getBigDecimal("total"),
                        rs.getInt("c"), rs.getInt("moved")))
                .list().forEach(row -> settled.put(row.storeId(), row));

        Map<Long, Integer> renting = new TreeMap<>();
        db.sql("""
                SELECT return_store_id AS sid, COUNT(*) AS c
                  FROM rental_order
                 WHERE status = 'RENTING' AND (:store IS NULL OR return_store_id = :store)
                 GROUP BY return_store_id
                """).param("store", storeId)
                .query((rs, n) -> Map.entry(rs.getLong("sid"), rs.getInt("c")))
                .list().forEach(entry -> renting.put(entry.getKey(), entry.getValue()));

        List<StoreStat> branches = new ArrayList<>();
        BigDecimal revenueTotal = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        int settledTotal = 0, rentingTotal = 0, relocationTotal = 0;
        Bookings bookings = Bookings.EMPTY;
        for (StoreStat stat : db.sql("""
                SELECT id, name, city FROM store WHERE (:store IS NULL OR id = :store) ORDER BY id
                """).param("store", storeId)
                .query((rs, n) -> new StoreStat(rs.getLong("id"), rs.getString("name"), rs.getString("city"),
                        "0.00", 0, 0, 0, orders.getOrDefault(rs.getLong("id"), Bookings.EMPTY))).list()) {
            Settled money = settled.get(stat.storeId());
            BigDecimal revenue = money == null ? BigDecimal.ZERO : money.total();
            int settledCount = money == null ? 0 : money.count();
            int relocationCount = money == null ? 0 : money.relocation();
            int rentingCount = renting.getOrDefault(stat.storeId(), 0);
            branches.add(new StoreStat(stat.storeId(), stat.storeName(), stat.city(),
                    revenue.setScale(2, RoundingMode.HALF_UP).toPlainString(), settledCount, rentingCount, relocationCount, stat.bookings()));
            bookings = bookings.plus(stat.bookings());
            revenueTotal = revenueTotal.add(revenue);
            settledTotal += settledCount;
            rentingTotal += rentingCount;
            relocationTotal += relocationCount;
        }
        return new StoreBoard(branches, revenueTotal.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                settledTotal, rentingTotal, relocationTotal, bookings, clock.instant());
    }

    private List<Day> revenueByDay(LocalDate start, LocalDate endExclusive) {
        return db.sql("""
                SELECT DATE(DATE_ADD(paid_at, INTERVAL 8 HOUR)) AS day, SUM(paid_amount) AS total
                  FROM settlement
                 WHERE paid_at >= ? AND paid_at < ?
                 GROUP BY DATE(DATE_ADD(paid_at, INTERVAL 8 HOUR))
                """).params(utcBoundary(start), utcBoundary(endExclusive))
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
                """).params(utcBoundary(start), utcBoundary(endExclusive))
                .query((rs, n) -> new Rank(rs.getString("model"), rs.getInt("c"))).list();
    }

    // MySQL DATETIME 按 UTC 时刻存储（连接设置为 UTC）；API 的 LocalDate 是北京营业日。
    // 转成明确的 UTC 无时区字面值绑定，避免依赖 Connector/J 对带时区参数或 JVM 默认时区的隐式转换。
    private static LocalDateTime utcBoundary(LocalDate day) {
        return day.atStartOfDay(ZONE).withZoneSameInstant(UTC).toLocalDateTime();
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
                LocalDate rentedUntil = in == null ? LocalDate.now(clock.withZone(ZONE))
                        : (in.isAfter(out) ? in.minusDays(1) : out);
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
