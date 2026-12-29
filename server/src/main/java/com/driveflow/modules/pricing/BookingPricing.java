package com.driveflow.modules.pricing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

/** B 维护的试算和下单复算入口。调用方在同一事务内先锁定车辆。 */
@Service
public class BookingPricing {
    public record Vehicle(long id, String plateNo, String brand, String model, BigDecimal dailyPrice, String status) {}
    public record Tier(int minDays, BigDecimal rate) {}
    public record Plan(long id, String code, String name, BigDecimal dailyFee, BigDecimal deductible, String terms) {}
    /** 费用分项。金额可为负（优惠），逐项相加等于应付金额。 */
    public record Item(String code, String label, String quantity, String unitPrice, String amount) {}
    /** 一次生效的计价参数。尾段与超时参数用于时分订单，自然日订单暂不套用。 */
    public record Rate(int versionNo, BigDecimal weekendRate, Tier[] tiers, BigDecimal hourRate,
                       BigDecimal overdueHourRate, int graceMinutes, int prepMinutes, BigDecimal prepFee) {}
    public record Offers(int versionNo, BigDecimal weekendRate, Tier[] tiers, BigDecimal hourRate,
                         BigDecimal overdueHourRate, int graceMinutes, int prepMinutes, BigDecimal prepFee,
                         List<Plan> protectionPlans) {}
    /** 车辆列表批量估价使用的参数快照，避免逐辆车重复读取版本与方案。 */
    public record RateCard(Rate rate, Plan basicPlan) {}
    public record Quote(String ruleVersion, String quoteFingerprint, List<String> dailyAmounts,
                        String subtotal, String discount, String total, String dailyPrice, int minDays, String rate,
                        Long pickupStoreId, Long returnStoreId, String relocationFee,
                        List<Item> items, String payable, String deposit,
                        Long protectionPlanId, String protectionPlan, String protectionTerms) {}
    public record Priced(long pricingId, Quote quote) {}
    public record Fees(BigDecimal localFee, BigDecimal remoteFee) {}
    private record Version(long id, int versionNo, BigDecimal weekendRate, String tiers, BigDecimal hourRate,
                           BigDecimal overdueHourRate, int graceMinutes, int prepMinutes, BigDecimal prepFee) {}

    private static final BigDecimal DEFAULT_HOUR_RATE = new BigDecimal("20.00");
    private static final int DEFAULT_GRACE_MINUTES = 30;
    private static final int DEFAULT_PREP_MINUTES = 30;
    private static final BigDecimal DEFAULT_PREP_FEE = new BigDecimal("20.00");

    private final JdbcClient db;
    private final ObjectMapper json;

    public BookingPricing(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Vehicle lockVehicle(long id) {
        return db.sql("SELECT id,plate_no,brand,model,daily_price,status FROM vehicle WHERE id=? FOR UPDATE")
                .param(id).query(Vehicle.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE"));
    }

    public Fees fees() {
        return db.sql("SELECT local_fee,remote_fee FROM relocation_fee_rule ORDER BY id DESC LIMIT 1")
                .query(Fees.class).single();
    }

    public BigDecimal fee(long pickup, long destination) {
        boolean local = db.sql("SELECT a.city=b.city FROM store a JOIN store b ON b.id=? WHERE a.id=?")
                .params(destination, pickup).query(Boolean.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "INVALID_STORE"));
        if (pickup == destination) return new BigDecimal("0.00");
        Fees rule = fees();
        return local ? rule.localFee() : rule.remoteFee();
    }

    public long location(long vehicleId) {
        return db.sql("SELECT current_store_id FROM vehicle WHERE id=?").param(vehicleId).query(Long.class).single();
    }

    /** 自然日订单的报价入口。时刻字段由 A 的时分排期接入后再扩展。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, LocalDate start, LocalDate end, Long pickup, Long destination) {
        return route(vehicle, start, end, pickup, destination, null);
    }

    /** 带保障方案的试算入口，供 /pricing/quotes 与后续 A 的报价扩展使用。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, LocalDate start, LocalDate end, Long pickup, Long destination, Long planVersionId) {
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long current = location(vehicle.id());
        if (pickup != null && current != pickup) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long target = destination == null ? current : destination;
        BigDecimal amount = fee(current, target);
        var version = latest(true);
        Plan plan = planVersionId == null ? null : plan(planVersionId);
        return new Priced(version.id(), calculate(vehicle, start, end, rate(version), plan, current, target, amount));
    }

    /**
     * T16/T19 时分订单试算入口：与自然日订单并存，互不影响。
     * A 在时分下单时以 startAt/endAt 调用；旧自然日 route 继续走原算法和原指纹。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced routeAt(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt,
                          Long pickup, Long destination, Long planVersionId) {
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long current = location(vehicle.id());
        if (pickup != null && current != pickup) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long target = destination == null ? current : destination;
        BigDecimal amount = fee(current, target);
        var version = latest(true);
        Plan plan = planVersionId == null ? null : plan(planVersionId);
        return new Priced(version.id(), calculateTimed(vehicle, startAt.toInstant(), endAt.toInstant(),
                rate(version), plan, current, target, amount));
    }

    /** 车辆列表使用的批量估价，不锁车也不占位。 */
    public RateCard rateCard() {
        Version version = latest(false);
        return new RateCard(rate(version), activePlan("BASIC"));
    }

    public String estimate(Vehicle vehicle, LocalDate start, LocalDate end, long pickup, long destination,
                           BigDecimal relocation, RateCard card) {
        return calculate(vehicle, start, end, card.rate(), card.basicPlan(), pickup, destination, relocation).total();
    }

    public Offers offers() {
        return offers(rate(latest(false)));
    }

    /** 续租只对新增时段报价：沿用原订单的计价版本与保障方案，不重复收整备费与异地费。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced routeRenewal(Vehicle vehicle, long pricingId, Long planVersionId,
                               OffsetDateTime from, OffsetDateTime to) {
        Version version = db.sql("""
                SELECT id,version_no,weekend_rate,tiers,hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee
                FROM pricing_version WHERE id=? FOR SHARE
                """).param(pricingId).query(Version.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "PRICING_UNAVAILABLE"));
        Plan plan = planVersionId == null ? null : db.sql("""
                SELECT id,code,name,daily_fee,deductible,terms FROM protection_plan_version WHERE id=?
                """).param(planVersionId).query(Plan.class).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_PROTECTION_PLAN"));
        return new Priced(version.id(), timed(vehicle, from.toInstant(), to.toInstant(), rate(version), plan,
                0, 0, BigDecimal.ZERO.setScale(2), false));
    }

    public List<Plan> plans() {
        return db.sql("""
                SELECT id,code,name,daily_fee,deductible,terms FROM protection_plan_version
                WHERE retired_at IS NULL ORDER BY daily_fee,id
                """).query(Plan.class).list();
    }

    public Plan activePlan(String code) {
        return db.sql("""
                SELECT id,code,name,daily_fee,deductible,terms FROM protection_plan_version
                WHERE code=? AND retired_at IS NULL
                """).param(code).query(Plan.class).optional().orElse(null);
    }

    public Plan plan(long versionId) {
        return db.sql("""
                SELECT id,code,name,daily_fee,deductible,terms FROM protection_plan_version
                WHERE id=? AND retired_at IS NULL
                """).param(versionId).query(Plan.class).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_PROTECTION_PLAN"));
    }

    public static BigDecimal defaultHourRate() {
        return DEFAULT_HOUR_RATE;
    }

    public static int defaultGraceMinutes() {
        return DEFAULT_GRACE_MINUTES;
    }

    public static int defaultPrepMinutes() {
        return DEFAULT_PREP_MINUTES;
    }

    public static BigDecimal defaultPrepFee() {
        return DEFAULT_PREP_FEE;
    }

    private Offers offers(Rate rate) {
        return new Offers(rate.versionNo(), rate.weekendRate(), rate.tiers(), rate.hourRate(), rate.overdueHourRate(),
                rate.graceMinutes(), rate.prepMinutes(), rate.prepFee(), plans());
    }

    private Rate rate(Version version) {
        return new Rate(version.versionNo(), version.weekendRate(), tiers(version), version.hourRate(),
                version.overdueHourRate(), version.graceMinutes(), version.prepMinutes(), version.prepFee());
    }

    private Version latest(boolean lock) {
        return db.sql("""
                SELECT id,version_no,weekend_rate,tiers,hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee
                FROM pricing_version ORDER BY version_no DESC LIMIT 1
                """ + (lock ? " FOR SHARE" : "")).query(Version.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "PRICING_UNAVAILABLE"));
    }

    private Tier[] tiers(Version version) {
        try {
            return json.readValue(version.tiers(), Tier[].class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("计价规则格式有误", e);
        }
    }

    /**
     * 自然日算法：每个日历日按该日星期取日价，整段只取一档长租折扣。
     * 保障按天数单独计费，与异地费都不参与折扣；分项合计等于应付金额。
     */
    static Quote calculate(Vehicle vehicle, LocalDate start, LocalDate end, Rate rate, Plan plan,
                           long pickup, long destination, BigDecimal relocation) {
        BigDecimal weekday = vehicle.dailyPrice().setScale(2, RoundingMode.HALF_UP);
        BigDecimal weekend = weekday.multiply(rate.weekendRate()).setScale(2, RoundingMode.HALF_UP);
        List<String> amounts = new ArrayList<>();
        int weekdayDays = 0;
        int weekendDays = 0;
        for (LocalDate day : start.datesUntil(end).toList()) {
            if (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) {
                weekendDays++;
                amounts.add(weekend.toPlainString());
            } else {
                weekdayDays++;
                amounts.add(weekday.toPlainString());
            }
        }
        int days = amounts.size();
        Tier tier = Arrays.stream(rate.tiers()).filter(t -> t.minDays() <= days)
                .max(Comparator.comparingInt(Tier::minDays)).orElse(new Tier(0, BigDecimal.ONE));
        BigDecimal subtotal = weekday.multiply(BigDecimal.valueOf(weekdayDays))
                .add(weekend.multiply(BigDecimal.valueOf(weekendDays))).setScale(2, RoundingMode.HALF_UP);
        BigDecimal rent = subtotal.multiply(tier.rate()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = subtotal.subtract(rent);
        BigDecimal protection = plan == null ? BigDecimal.ZERO.setScale(2)
                : plan.dailyFee().multiply(BigDecimal.valueOf(days)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal payable = rent.add(protection).add(relocation).setScale(2, RoundingMode.HALF_UP);

        List<Item> items = new ArrayList<>();
        if (weekdayDays > 0) {
            items.add(new Item("DAY_RENT", "工作日日租", String.valueOf(weekdayDays), weekday.toPlainString(),
                    weekday.multiply(BigDecimal.valueOf(weekdayDays)).toPlainString()));
        }
        if (weekendDays > 0) {
            items.add(new Item("WEEKEND_RENT", "周末日租（系数 " + rate.weekendRate().toPlainString() + "）",
                    String.valueOf(weekendDays), weekend.toPlainString(),
                    weekend.multiply(BigDecimal.valueOf(weekendDays)).toPlainString()));
        }
        if (discount.signum() > 0) {
            String fold = tier.rate().multiply(BigDecimal.TEN).stripTrailingZeros().toPlainString();
            items.add(new Item("TIER_DISCOUNT", "长租优惠（满 " + tier.minDays() + " 天 " + fold + " 折）", "1",
                    "-" + discount.toPlainString(), "-" + discount.toPlainString()));
        }
        if (plan != null) {
            items.add(new Item("PROTECTION", "保障 · " + plan.name(), String.valueOf(days),
                    plan.dailyFee().toPlainString(), protection.toPlainString()));
        }
        if (relocation.signum() > 0) {
            items.add(new Item("RELOCATION", "异地还车费", "1", relocation.toPlainString(), relocation.toPlainString()));
        }

        String material = List.of(vehicle.id(), start, end, vehicle.dailyPrice(), rate.versionNo(), amounts,
                tier.minDays(), tier.rate(), pickup, destination, relocation,
                plan == null ? 0L : plan.id(), items, payable).toString();
        return new Quote(String.valueOf(rate.versionNo()), fingerprint(material), amounts, subtotal.toPlainString(),
                discount.toPlainString(), payable.toPlainString(), vehicle.dailyPrice().toPlainString(),
                tier.minDays(), tier.rate().toPlainString(), pickup, destination, relocation.toPlainString(),
                items, payable.toPlainString(), null,
                plan == null ? null : plan.id(), plan == null ? null : plan.name(), plan == null ? null : plan.terms());
    }

    private static String fingerprint(String material) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    /**
     * T16 时分算法（参数由 B 的计价版本维护）：
     * 每满 24 小时计一日，按该 24 小时段起点的北京星期取日价；完整日数决定长租档位，折扣仅作用于完整日租金。
     * 尾段不足 24 小时按每开始一小时收 hourRate，最高为该段日价。保障按每开始 24 小时计一天；
     * 整备费每个时分订单收一次；异地费只收一次。分项合计恒等于应付金额。
     */
    static Quote calculateTimed(Vehicle vehicle, Instant start, Instant end, Rate rate, Plan plan,
                                long pickup, long destination, BigDecimal relocation) {
        return timed(vehicle, start, end, rate, plan, pickup, destination, relocation, true);
    }

    private static Quote timed(Vehicle vehicle, Instant start, Instant end, Rate rate, Plan plan,
                               long pickup, long destination, BigDecimal relocation, boolean chargePrep) {
        long totalMinutes = Duration.between(start, end).toMinutes();
        if (totalMinutes < 30 || totalMinutes > 90L * 24 * 60 || totalMinutes % 30 != 0) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        }
        BigDecimal weekday = vehicle.dailyPrice().setScale(2, RoundingMode.HALF_UP);
        BigDecimal weekend = weekday.multiply(rate.weekendRate()).setScale(2, RoundingMode.HALF_UP);
        long fullDays = totalMinutes / (24 * 60);
        long tailMinutes = totalMinutes % (24 * 60);

        List<String> amounts = new ArrayList<>();
        int weekdayDays = 0;
        int weekendDays = 0;
        for (long i = 0; i < fullDays; i++) {
            ZonedDateTime blockStart = start.plus(Duration.ofDays(i)).atZone(BEIJING);
            if (blockStart.getDayOfWeek() == DayOfWeek.SATURDAY || blockStart.getDayOfWeek() == DayOfWeek.SUNDAY) {
                weekendDays++;
                amounts.add(weekend.toPlainString());
            } else {
                weekdayDays++;
                amounts.add(weekday.toPlainString());
            }
        }
        int days = (int) fullDays;
        Tier tier = Arrays.stream(rate.tiers()).filter(t -> t.minDays() <= days)
                .max(Comparator.comparingInt(Tier::minDays)).orElse(new Tier(0, BigDecimal.ONE));
        BigDecimal subtotal = weekday.multiply(BigDecimal.valueOf(weekdayDays))
                .add(weekend.multiply(BigDecimal.valueOf(weekendDays))).setScale(2, RoundingMode.HALF_UP);
        BigDecimal rent = subtotal.multiply(tier.rate()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = subtotal.subtract(rent);

        long tailHours = tailMinutes == 0 ? 0 : (tailMinutes + 59) / 60; // 每开始一小时
        BigDecimal tailAmount = BigDecimal.ZERO.setScale(2);
        if (tailHours > 0) {
            ZonedDateTime tailStart = start.plus(Duration.ofDays(fullDays)).atZone(BEIJING);
            boolean tailWeekend = tailStart.getDayOfWeek() == DayOfWeek.SATURDAY
                    || tailStart.getDayOfWeek() == DayOfWeek.SUNDAY;
            BigDecimal cap = tailWeekend ? weekend : weekday;
            tailAmount = rate.hourRate().multiply(BigDecimal.valueOf(tailHours)).setScale(2, RoundingMode.HALF_UP);
            if (tailAmount.compareTo(cap) > 0) tailAmount = cap;
        }

        // 保障按每开始 24 小时计一天：不足一日按一日，尾段存在时再加一天。
        long protectionUnits = fullDays + (tailMinutes > 0 ? 1 : 0);
        BigDecimal protection = plan == null ? BigDecimal.ZERO.setScale(2)
                : plan.dailyFee().multiply(BigDecimal.valueOf(protectionUnits)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal prepFee = (chargePrep && rate.prepFee() != null ? rate.prepFee() : BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal payable = rent.add(tailAmount).add(protection).add(prepFee).add(relocation)
                .setScale(2, RoundingMode.HALF_UP);

        List<Item> items = new ArrayList<>();
        if (weekdayDays > 0) {
            items.add(new Item("DAY_RENT", "工作日日租", String.valueOf(weekdayDays), weekday.toPlainString(),
                    weekday.multiply(BigDecimal.valueOf(weekdayDays)).toPlainString()));
        }
        if (weekendDays > 0) {
            items.add(new Item("WEEKEND_RENT", "周末日租（系数 " + rate.weekendRate().toPlainString() + "）",
                    String.valueOf(weekendDays), weekend.toPlainString(),
                    weekend.multiply(BigDecimal.valueOf(weekendDays)).toPlainString()));
        }
        if (discount.signum() > 0) {
            String fold = tier.rate().multiply(BigDecimal.TEN).stripTrailingZeros().toPlainString();
            items.add(new Item("TIER_DISCOUNT", "长租优惠（满 " + tier.minDays() + " 天 " + fold + " 折）", "1",
                    "-" + discount.toPlainString(), "-" + discount.toPlainString()));
        }
        if (tailHours > 0) {
            items.add(new Item("TAIL_HOURS", "尾段小时费", String.valueOf(tailHours),
                    rate.hourRate().toPlainString(), tailAmount.toPlainString()));
        }
        if (plan != null) {
            items.add(new Item("PROTECTION", "保障 · " + plan.name(), String.valueOf(protectionUnits),
                    plan.dailyFee().toPlainString(), protection.toPlainString()));
        }
        if (prepFee.signum() > 0) {
            items.add(new Item("PREP_FEE", "整备费", "1", prepFee.toPlainString(), prepFee.toPlainString()));
        }
        if (relocation.signum() > 0) {
            items.add(new Item("RELOCATION", "异地还车费", "1", relocation.toPlainString(), relocation.toPlainString()));
        }

        String material = List.of(vehicle.id(), start, end, vehicle.dailyPrice(), rate.versionNo(), amounts,
                tier.minDays(), tier.rate(), pickup, destination, relocation, plan == null ? 0L : plan.id(), items,
                payable, rate.hourRate(), rate.prepFee(), rate.prepMinutes(), rate.graceMinutes(), chargePrep).toString();
        return new Quote(String.valueOf(rate.versionNo()), fingerprint(material), amounts, subtotal.toPlainString(),
                discount.toPlainString(), payable.toPlainString(), vehicle.dailyPrice().toPlainString(),
                tier.minDays(), tier.rate().toPlainString(), pickup, destination, relocation.toPlainString(),
                items, payable.toPlainString(), null,
                plan == null ? null : plan.id(), plan == null ? null : plan.name(), plan == null ? null : plan.terms());
    }
}
