package com.driveflow.modules.order;

import com.driveflow.modules.order.OrderData.Row;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

@Service
public class Availability {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** 分时订单最早出车：约定取车时刻前 2 小时。 */
    public static final Duration PICKUP_EARLY = Duration.ofHours(2);
    /** 未取车保留：约定取车后 2 小时或约定归还时刻，取较早者。 */
    public static final Duration PICKUP_GRACE = Duration.ofHours(2);
    private static final long SLOT_SECONDS = 1800; // 半小时一档
    private static final long MIN_MINUTES = 30;
    private static final long MAX_MINUTES = 90L * 24 * 60;

    private final JdbcClient db;
    private final Clock clock;

    public Availability(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public LocalDate today() {
        return localTime().toLocalDate();
    }

    public LocalDateTime localTime() {
        return LocalDateTime.ofInstant(clock.instant(), ZONE);
    }

    public Instant now() {
        return clock.instant();
    }

    /** 自然日订单：保持首版 1 至 90 天规则。 */
    public void validate(LocalDate start, LocalDate end) {
        if (start == null || end == null || start.isBefore(today()) || !end.isAfter(start)
                || end.getYear() > 9999 || end.isAfter(start.plusDays(90))) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
    }

    /**
     * T16 时分订单：北京时间每半小时一档，租期 30 分钟至 90 × 24 小时，约定取车时刻须在将来。
     * 入参可带任意偏移，一律换算到瞬时再判断边界与时长。
     */
    public void validateTime(OffsetDateTime startAt, OffsetDateTime endAt) {
        validateSpan(startAt, endAt);
        if (startAt != null && !startAt.toInstant().isAfter(clock.instant())) throw invalidTime();
    }

    /** 只校验半小时边界与 30 分钟至 90 天租期，不要求取车时刻在未来（续租沿用原取车时刻）。 */
    public void validateSpan(OffsetDateTime startAt, OffsetDateTime endAt) {
        if (startAt == null || endAt == null) throw invalidTime();
        Instant start = startAt.toInstant(), end = endAt.toInstant();
        if (start.getNano() != 0 || end.getNano() != 0 || start.getEpochSecond() % SLOT_SECONDS != 0
                || end.getEpochSecond() % SLOT_SECONDS != 0) {
            throw invalidTime();
        }
        long minutes = Duration.between(start, end).toMinutes();
        if (minutes < MIN_MINUTES || minutes > MAX_MINUTES) throw invalidTime();
    }

    private static ResponseStatusException invalidTime() {
        return new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
    }

    /** 取车和归还分别落在对应门店的营业区间 [开门, 闭店)；开门可选，闭店整点不可选。 */
    public void validateBusinessHours(Long storeId, OffsetDateTime at) {
        if (storeId == null || at == null) return;
        StoreHours hours = db.sql("SELECT open_hour, close_hour FROM store WHERE id=?")
                .param(storeId).query(StoreHours.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STORE"));
        LocalTime local = at.atZoneSameInstant(ZONE).toLocalTime();
        int minute = local.getHour() * 60 + local.getMinute();
        if (minute < hours.openHour() * 60 || minute >= hours.closeHour() * 60) {
            throw new ResponseStatusException(BAD_REQUEST, "OUTSIDE_BUSINESS_HOURS");
        }
    }

    public record StoreHours(int openHour, int closeHour) {}

    /** 未取车保留截止：约定取车后 2 小时与约定归还时刻取较早者。 */
    public static Instant pickupDeadline(Instant startAt, Instant endAt) {
        Instant graceEnd = startAt.plus(PICKUP_GRACE);
        return graceEnd.isBefore(endAt) ? graceEnd : endAt;
    }

    public static Instant pickupDeadline(Row row) {
        return row.startAt() == null ? null : pickupDeadline(row.startAt(), row.endAt());
    }

    /** 分时订单出车窗口：约定取车前 2 小时至 min(约定取车后 2 小时，约定归还) 前。 */
    public static boolean withinPickupWindow(Instant startAt, Instant endAt, Instant now) {
        if (startAt == null || endAt == null || now == null) return false;
        return !now.isBefore(startAt.minus(PICKUP_EARLY)) && now.isBefore(pickupDeadline(startAt, endAt));
    }

    // 下架或维保前，调用方已锁车。租期上限不能用作预约提前量上限。
    public boolean hasActiveOrders(long vehicleId) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM rental_order WHERE vehicle_id=? AND
                  (status='RENTING'
                   OR (status IN ('PENDING','APPROVED') AND start_at IS NULL AND start_date>=?)
                   OR (status IN ('PENDING','APPROVED') AND start_at IS NOT NULL
                       AND ? < LEAST(DATE_ADD(start_at, INTERVAL 2 HOUR), end_at))))
                """).params(vehicleId, today(), Timestamp.from(clock.instant())).query(Boolean.class).single();
    }

    // B 的日历和下单使用同一查询。逾期未还将阻止所有新约。
    public Set<Long> occupied(Collection<Long> ids, LocalDate start, LocalDate end) {
        return periods(ids, start, end).stream().map(Period::vehicleId).collect(Collectors.toSet());
    }

    // 异地归还会改变后续取车位置。只允许在该车最后一笔有效预约之后安排异地订单。
    public Set<Long> blocked(Collection<Long> ids, LocalDate start, LocalDate end, Long destination) {
        var result = new HashSet<>(occupied(ids, start, end));
        // 自助还车提交后、复核完成前由原单继续占车，等待期间不能再承诺给新订单。
        result.addAll(pendingSelfReturns(ids, null));
        if (ids.isEmpty() || destination == null) return result;
        result.addAll(db.sql("""
                SELECT DISTINCT o.vehicle_id FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id
                WHERE o.vehicle_id IN (:ids) AND o.status IN ('PENDING','APPROVED')
                  AND v.current_store_id<>:dest
                  AND ((o.start_at IS NULL AND o.start_date>=:end)
                    OR (o.start_at IS NOT NULL AND DATE(DATE_ADD(o.start_at, INTERVAL 8 HOUR))>=:end))
                """).param("ids", ids).param("end", end).param("dest", destination).query(Long.class).list());
        return result;
    }

    /**
     * T16 时分下单可用性：新时段 [startAt, endAt) 与既有有效订单的占用
     * [start_at, end_at + 整备分钟) 冲突、旧自然日单按覆盖日期保守冲突、逾期未还或尾单异地衔接冲突时返回车辆。
     * 调用方须已持有车辆行锁，并在同一事务内复核。
     */
    public Set<Long> blockedAt(Collection<Long> ids, Instant startAt, Instant endAt, Long destination) {
        return blockedAt(ids, startAt, endAt, destination, null, latestPrepMinutes());
    }

    /** 同上，排除正在申请改单/续租/换车的本单，避免与自己冲突。 */
    public Set<Long> blockedAt(Collection<Long> ids, Instant startAt, Instant endAt, Long destination, Long excludeOrderId) {
        return blockedAt(ids, startAt, endAt, destination, excludeOrderId, latestPrepMinutes());
    }

    /**
     * 新行程按 [取车, 归还 + 本单整备) 占车；既有订单按各自成交版本的整备时长占车。
     * 改单/续租/换车调用时必须传入本单将要采用的整备时长，不能统一用最新规则。
     */
    public Set<Long> blockedAt(Collection<Long> ids, Instant startAt, Instant endAt, Long destination,
                               Long excludeOrderId, int prepMinutes) {
        if (ids.isEmpty()) return Set.of();
        Instant now = clock.instant();
        Instant newEndWithPrep = endAt.plus(Duration.ofMinutes(Math.max(0, prepMinutes)));
        long exclude = excludeOrderId == null ? -1L : excludeOrderId;
        Set<Long> result = new HashSet<>();
        result.addAll(pendingSelfReturns(ids, excludeOrderId));
        // 逾期未还（时分按约定归还时刻，旧单按归还日）暂停该车所有新约。
        result.addAll(db.sql("""
                SELECT DISTINCT vehicle_id FROM rental_order
                 WHERE vehicle_id IN (:ids) AND (
                   (status='RENTING' AND start_at IS NULL AND end_date < :today)
                   OR (status='RENTING' AND start_at IS NOT NULL AND end_at < :now))
                   AND (:exclude < 0 OR id <> :exclude)
                """).param("ids", ids).param("today", today()).param("now", Timestamp.from(now))
                .param("exclude", exclude)
                .query(Long.class).list());
        // 已验收归还的车辆须完成整备（入库时刻 + 计价版本的整备分钟）后才恢复可租。
        result.addAll(db.sql("""
                SELECT DISTINCT o.vehicle_id FROM handover h JOIN rental_order o ON o.id=h.order_id
                  JOIN pricing_version p ON p.id=o.pricing_id
                 WHERE o.vehicle_id IN (:ids) AND h.kind='IN' AND h.accepted_at IS NOT NULL
                   AND DATE_ADD(h.accepted_at, INTERVAL p.prep_minutes MINUTE) > :now
                """).param("ids", ids).param("now", Timestamp.from(now)).query(Long.class).list());
        // 既有有效时分单占用 [start_at, end_at + 整备)；待审/已批准在取车截止后不再占车。
        result.addAll(db.sql("""
                SELECT DISTINCT o.vehicle_id FROM rental_order o JOIN pricing_version p ON p.id=o.pricing_id
                 WHERE o.vehicle_id IN (:ids) AND o.start_at IS NOT NULL
                   AND (o.status='RENTING' OR (o.status IN ('PENDING','APPROVED')
                        AND :now < LEAST(DATE_ADD(o.start_at, INTERVAL 2 HOUR), o.end_at)))
                   AND o.start_at < :endWithPrep AND (DATE_ADD(o.end_at, INTERVAL p.prep_minutes MINUTE) > :start
                        OR o.pickup_store_id <> o.return_store_id)
                   AND (:exclude < 0 OR o.id <> :exclude)
                """).param("ids", ids).param("now", Timestamp.from(now)).param("start", Timestamp.from(startAt))
                .param("endWithPrep", Timestamp.from(newEndWithPrep)).param("exclude", exclude).query(Long.class).list());
        // 旧自然日单继续占车：按其覆盖的北京日期与新时段保守判断。
        LocalDate first = startAt.atZone(ZONE).toLocalDate();
        LocalDate last = newEndWithPrep.atZone(ZONE).toLocalDate();
        result.addAll(db.sql("""
                SELECT DISTINCT vehicle_id FROM rental_order
                 WHERE vehicle_id IN (:ids) AND start_at IS NULL
                   AND (status='RENTING' OR (status IN ('PENDING','APPROVED') AND start_date >= :today))
                   AND start_date <= :last AND (end_date > :first OR pickup_store_id <> return_store_id)
                   AND (:exclude < 0 OR id <> :exclude)
                """).param("ids", ids).param("today", today()).param("first", first).param("last", last)
                .param("exclude", exclude)
                .query(Long.class).list());
        // 异地尾单约束：车辆当前位置不是新单还车店时，之后不能再有有效预约。
        if (destination != null) {
            result.addAll(db.sql("""
                    SELECT DISTINCT o.vehicle_id FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id
                     WHERE o.vehicle_id IN (:ids) AND o.status IN ('PENDING','APPROVED')
                       AND v.current_store_id <> :dest
                       AND ((o.start_at IS NULL AND o.start_date >= :last)
                         OR (o.start_at >= :endWithPrep AND :now < LEAST(DATE_ADD(o.start_at, INTERVAL 2 HOUR), o.end_at)))
                       AND (:exclude < 0 OR o.id <> :exclude)
                    """).param("ids", ids).param("dest", destination).param("last", last)
                    .param("endWithPrep", Timestamp.from(newEndWithPrep)).param("now", Timestamp.from(now))
                    .param("exclude", exclude).query(Long.class).list());
        }
        return result;
    }

    /** 同一车辆存在待复核的自助还车时停接新单，直到门店通过或退回。 */
    private Set<Long> pendingSelfReturns(Collection<Long> ids, Long excludeOrderId) {
        if (ids.isEmpty()) return Set.of();
        return new HashSet<>(db.sql("""
                SELECT DISTINCT o.vehicle_id
                  FROM self_handover s JOIN rental_order o ON o.id=s.order_id
                 WHERE o.vehicle_id IN (:ids) AND s.kind='RETURN' AND s.status='PENDING_REVIEW'
                   AND (:exclude < 0 OR o.id <> :exclude)
                """).param("ids", ids).param("exclude", excludeOrderId == null ? -1L : excludeOrderId)
                .query(Long.class).list());
    }

    public record Day(LocalDate date, boolean available) {}
    private record Period(long vehicleId, LocalDate startDate, LocalDate endDate,
                          boolean overdue, boolean crossStore) {}

    public List<Day> calendar(long id, LocalDate start, LocalDate end, boolean pickupMatches, boolean crossStore) {
        var blocked = periods(List.of(id), start, end);
        boolean waitingSelfReturn = !pendingSelfReturns(List.of(id), null).isEmpty();
        LocalDate nextPickup = crossStore ? db.sql("""
                SELECT MIN(d) FROM (
                  SELECT start_date AS d FROM rental_order
                   WHERE vehicle_id=? AND status IN ('PENDING','APPROVED') AND start_at IS NULL AND start_date>=?
                  UNION ALL
                  SELECT DATE(DATE_ADD(start_at, INTERVAL 8 HOUR)) AS d FROM rental_order
                   WHERE vehicle_id=? AND status IN ('PENDING','APPROVED') AND start_at IS NOT NULL
                     AND DATE(DATE_ADD(start_at, INTERVAL 8 HOUR))>=?
                ) t
                """).params(id, start, id, start).query((rs, n) -> rs.getObject(1, LocalDate.class))
                .optional().orElse(null) : null;
        return start.datesUntil(end).map(day -> new Day(day,
                pickupMatches && !waitingSelfReturn && (nextPickup == null || !nextPickup.isAfter(day))
                && blocked.stream().noneMatch(p -> p.overdue() || (!day.isBefore(p.startDate())
                    && (p.crossStore() || day.isBefore(p.endDate())))))).toList();
    }

    private List<Period> periods(Collection<Long> ids, LocalDate start, LocalDate end) {
        validate(start, end);
        if (ids.isEmpty()) return List.of();
        var legacy = db.sql("""
                SELECT vehicle_id,start_date,end_date,(status='RENTING' AND end_date < :today) AS overdue,
                  (pickup_store_id<>return_store_id) AS cross_store
                FROM rental_order
                WHERE vehicle_id IN (:ids) AND start_at IS NULL AND (
                  ((status='RENTING' AND end_date < :today)
                  OR (pickup_store_id<>return_store_id AND start_date<:end AND
                    (status='RENTING' OR (status IN ('PENDING','APPROVED') AND start_date>=:today))))
                  OR (start_date < :end AND end_date > :start AND
                      (status='RENTING' OR (status IN ('PENDING','APPROVED') AND start_date >= :today))))
                """).param("ids", ids).param("start", start).param("end", end).param("today", today())
                .query(Period.class).list();
        // 时分单按覆盖的北京日期保守折算，供日级检索与日历继续可用。
        Instant now = clock.instant();
        var timed = db.sql("""
                SELECT o.vehicle_id,o.start_at,o.end_at,o.status,(o.pickup_store_id<>o.return_store_id) AS cross_store
                  FROM rental_order o
                 WHERE o.vehicle_id IN (:ids) AND o.start_at IS NOT NULL
                   AND (o.status='RENTING' OR (o.status IN ('PENDING','APPROVED')
                        AND :now < LEAST(DATE_ADD(o.start_at, INTERVAL 2 HOUR), o.end_at)))
                """).param("ids", ids).param("now", Timestamp.from(now))
                .query((rs, n) -> {
                    Instant startAt = rs.getTimestamp("start_at").toInstant();
                    Instant endAt = rs.getTimestamp("end_at").toInstant();
                    LocalDate from = startAt.atZone(ZONE).toLocalDate();
                    LocalDate to = endAt.atZone(ZONE).toLocalDate().plusDays(1);
                    boolean overdue = "RENTING".equals(rs.getString("status")) && endAt.isBefore(now);
                    return new Period(rs.getLong("vehicle_id"), from, to, overdue, rs.getBoolean("cross_store"));
                }).list();
        var result = new java.util.ArrayList<Period>(legacy);
        // 时分单按日期与查询区间相交时保留；逾期未还和跨店在租会持续改变可租资格，
        // 即使其日期块已经过去，也要继续阻断后续新约（与 blockedAt 的规则一致）。
        timed.stream().filter(p -> p.overdue()
                || (p.crossStore() ? p.startDate().isBefore(end)
                    : p.startDate().isBefore(end) && p.endDate().isAfter(start))).forEach(result::add);
        return result;
    }

    /** 新建订单使用最新版本；改单/续租/换车按各自成交版本读取整备时长。 */
    public int latestPrepMinutes() {
        return db.sql("SELECT prep_minutes FROM pricing_version ORDER BY version_no DESC LIMIT 1")
                .query(Integer.class).optional().orElse(0);
    }

    public int prepMinutes(long pricingVersionId) {
        return db.sql("SELECT prep_minutes FROM pricing_version WHERE id=?")
                .param(pricingVersionId).query(Integer.class).optional().orElse(0);
    }
}
