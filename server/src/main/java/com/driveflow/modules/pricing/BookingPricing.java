package com.driveflow.modules.pricing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.driveflow.modules.user.license.DriverLicenseService;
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
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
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
    public record PackageTerms(String code, String name, int minDays, BigDecimal discountRate) {
        public PackageTerms {
            // MySQL's JSON storage drops trailing zeros. Match rental_package.discount_rate on reload.
            discountRate = discountRate.setScale(4);
        }
    }
    public record Quote(String ruleVersion, String quoteFingerprint, List<String> dailyAmounts,
                        String subtotal, String discount, String total, String dailyPrice, int minDays, String rate,
                        Long pickupStoreId, Long returnStoreId, String relocationFee,
                        List<Item> items, String payable, String deposit,
                        Long protectionPlanId, String protectionPlan, String protectionTerms,
                        @JsonInclude(JsonInclude.Include.NON_NULL) PackageTerms packageTerms,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Integer usedPoints,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String pointsDiscount) {
        public Quote(String ruleVersion, String quoteFingerprint, List<String> dailyAmounts,
                     String subtotal, String discount, String total, String dailyPrice, int minDays, String rate,
                     Long pickupStoreId, Long returnStoreId, String relocationFee,
                     List<Item> items, String payable, String deposit,
                     Long protectionPlanId, String protectionPlan, String protectionTerms,
                     PackageTerms packageTerms) {
            this(ruleVersion, quoteFingerprint, dailyAmounts, subtotal, discount, total, dailyPrice, minDays, rate,
                    pickupStoreId, returnStoreId, relocationFee, items, payable, deposit,
                    protectionPlanId, protectionPlan, protectionTerms, packageTerms, null, null);
        }

        public Quote(String ruleVersion, String quoteFingerprint, List<String> dailyAmounts,
                     String subtotal, String discount, String total, String dailyPrice, int minDays, String rate,
                     Long pickupStoreId, Long returnStoreId, String relocationFee,
                     List<Item> items, String payable, String deposit,
                     Long protectionPlanId, String protectionPlan, String protectionTerms) {
            this(ruleVersion, quoteFingerprint, dailyAmounts, subtotal, discount, total, dailyPrice, minDays, rate,
                    pickupStoreId, returnStoreId, relocationFee, items, payable, deposit,
                    protectionPlanId, protectionPlan, protectionTerms, null);
        }

        public Quote withFingerprint(String fingerprint) {
            return new Quote(ruleVersion, fingerprint, dailyAmounts, subtotal, discount, total, dailyPrice,
                    minDays, rate, pickupStoreId, returnStoreId, relocationFee, items, payable, deposit,
                    protectionPlanId, protectionPlan, protectionTerms, packageTerms, usedPoints, pointsDiscount);
        }
    }
    /** 改单或续租试算的对比明细。delta 为正表示补款，为负表示退款；续租时 next 是新增部分的增量报价。 */
    public record ChangeLine(String code, String label, String before, String after, String delta) {}
    public record ChangeQuote(String kind, String ruleVersion, String validUntil, Quote original, Quote next,
                              String delta, String newTotal, List<ChangeLine> lines) {}
    public record Priced(long pricingId, Quote quote) {}
    public record Fees(BigDecimal localFee, BigDecimal remoteFee) {}
    private record Version(long id, int versionNo, BigDecimal weekendRate, String tiers, BigDecimal hourRate,
                           BigDecimal overdueHourRate, int graceMinutes, int prepMinutes, BigDecimal prepFee) {}

    private static final BigDecimal DEFAULT_HOUR_RATE = new BigDecimal("20.00");
    private static final int DEFAULT_GRACE_MINUTES = 30;
    private static final int DEFAULT_PREP_MINUTES = 30;
    private static final BigDecimal DEFAULT_PREP_FEE = new BigDecimal("20.00");
    /** T18/T19 押金口径：车辆押金 2,000 元（模拟免押可免），违章押金 500 元/单（不参与免押）。 */
    public static final BigDecimal VEHICLE_DEPOSIT = new BigDecimal("2000.00");
    public static final BigDecimal TRAFFIC_DEPOSIT = new BigDecimal("500.00");
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final long MAX_MINUTES = 90L * 24 * 60;
    public static final Duration CHANGE_QUOTE_TTL = Duration.ofMinutes(15);

    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;
    private final DriverLicenseService licenses;

    public BookingPricing(JdbcClient db, ObjectMapper json, Clock clock, DriverLicenseService licenses) {
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.licenses = licenses;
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

    private String gearbox(long vehicleId) {
        return db.sql("SELECT gearbox FROM vehicle WHERE id=?").param(vehicleId).query(String.class).single();
    }

    /** 自然日订单的报价入口。时刻字段由 A 的时分排期接入后再扩展。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, LocalDate start, LocalDate end, Long pickup, Long destination) {
        return route(vehicle, start, end, pickup, destination, null);
    }

    /** 带保障方案的试算入口，供 /pricing/quotes 与后续 A 的报价扩展使用。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, LocalDate start, LocalDate end, Long pickup, Long destination, Long planVersionId) {
        return route(vehicle, start, end, pickup, destination, planVersionId, null);
    }

    /** 传入 userId 时按 C 的驾驶资格结果判断模拟免押；不传按非免押冻结 2,500 元。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, LocalDate start, LocalDate end, Long pickup, Long destination,
                        Long planVersionId, Long userId) {
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long current = location(vehicle.id());
        if (pickup != null && current != pickup) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long target = destination == null ? current : destination;
        BigDecimal amount = fee(current, target);
        var version = latest(true);
        Plan plan = planVersionId == null ? null : plan(planVersionId);
        Quote quote = calculate(vehicle, start, end, rate(version), plan, current, target, amount);
        return new Priced(version.id(), applyDeposit(quote, userId, start, end, gearbox(vehicle.id())));
    }

    /**
     * 带取还时刻的试算入口（T16、T19）。startAt/endAt 可带任意偏移，内部统一换算为北京时间。
     * 调用方仍需在同一事务内先锁车并按 A 的排期入口检查占用。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt, Long pickup, Long destination,
                        Long planVersionId) {
        return route(vehicle, startAt, endAt, pickup, destination, planVersionId, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Priced route(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt, Long pickup, Long destination,
                        Long planVersionId, Long userId) {
        OffsetDateTime start = slot(startAt);
        OffsetDateTime end = slot(endAt);
        checkDuration(start, end);
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long current = location(vehicle.id());
        if (pickup != null && current != pickup) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long from = pickup == null ? current : pickup;
        long to = destination == null ? current : destination;
        requireBusinessHours(from, start);
        requireBusinessHours(to, end);
        BigDecimal amount = fee(from, to);
        var version = latest(true);
        Plan plan = planVersionId == null ? null : plan(planVersionId);
        Quote quote = calculateAt(vehicle, start, end, rate(version), plan, from, to, amount);
        return new Priced(version.id(), applyDeposit(quote, userId, start.atZoneSameInstant(BEIJING).toLocalDate(),
                end.atZoneSameInstant(BEIJING).toLocalDate(), gearbox(vehicle.id())));
    }

    /**
     * A1 在最新 main 中已接入的时分试算入口名，保留给 OrderService/OrderController 调用。
     * 实际算法与校验统一走 B 的 route(...OffsetDateTime...)，避免两套时分计价逐渐分叉。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced routeAt(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt,
                          Long pickup, Long destination, Long planVersionId) {
        return routeAt(vehicle, startAt, endAt, pickup, destination, planVersionId, null);
    }

    /** 评审补充：真实订单入口传当前承租人 userId，routeAt 才能按 C 的模拟免押资格返回 500/2500 押金。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced routeAt(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt,
                          Long pickup, Long destination, Long planVersionId, Long userId) {
        return route(vehicle, startAt, endAt, pickup, destination, planVersionId, userId);
    }

    /**
     * 评审并接入 A 的续租增量报价入口（对应 A 未合并分支 feat/3-rental-completion 的签名）。
     * 从原约定归还时刻另起一段，沿用成交 pricing_id 与保障版本，不重复收整备费和原异地费；增量不追加押金。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced routeRenewal(Vehicle vehicle, long pricingId, Long planVersionId,
                               OffsetDateTime from, OffsetDateTime to) {
        return routeRenewal(vehicle, pricingId, planVersionId, from, to, vehicle.dailyPrice());
    }

    /** 续租新增时段沿用成交报价的日租原价，不随车辆后来调价或故障换车现价变化。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Priced routeRenewal(Vehicle vehicle, long pricingId, Long planVersionId,
                               OffsetDateTime from, OffsetDateTime to, BigDecimal contractedDailyPrice) {
        OffsetDateTime start = slot(from);
        OffsetDateTime end = slot(to);
        checkDuration(start, end);
        Version version = db.sql("""
                SELECT id,version_no,weekend_rate,tiers,hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee
                FROM pricing_version WHERE id=? FOR SHARE
                """).param(pricingId).query(Version.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "PRICING_UNAVAILABLE"));
        Plan plan = planVersionId == null ? null : planVersion(planVersionId);
        Vehicle pricedVehicle = new Vehicle(vehicle.id(), vehicle.plateNo(), vehicle.brand(), vehicle.model(),
                contractedDailyPrice == null ? vehicle.dailyPrice() : contractedDailyPrice, vehicle.status());
        Quote increment = calculateSegment(pricedVehicle, start, end, rate(version), plan, 0, 0,
                BigDecimal.ZERO.setScale(2), false, "EXTEND");
        return new Priced(version.id(), increment);
    }

    /** 车辆列表按整段时分行程批量估价时使用；与确认页 quote 使用同一算法。 */
    public String estimateAt(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt, long pickup, long destination,
                             BigDecimal relocation, RateCard card) {
        return calculateAt(vehicle, startAt, endAt, card.rate(), card.basicPlan(), pickup, destination, relocation)
                .total();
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

    /** 续租沿用的是成交时的方案版本，停用后仍可读取历史版本。 */
    public Plan planVersion(long versionId) {
        return db.sql("""
                SELECT id,code,name,daily_fee,deductible,terms FROM protection_plan_version WHERE id=?
                """).param(versionId).query(Plan.class).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_PROTECTION_PLAN"));
    }

    /** D 结算使用的成交版本参数。 */
    public Rate rateOf(String ruleVersion) {
        try {
            return rate(version(Integer.parseInt(ruleVersion)));
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_RULE_VERSION");
        }
    }

    /**
     * 改单预览：保留取车店和车辆，按当前生效规则重算替代行程，原价取自已保存的成交快照。
     * 实际审批仍由 A 在锁内复核版本、库存与差额后生效。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChangeQuote modify(Quote original, Vehicle vehicle, OffsetDateTime newStartAt, OffsetDateTime newEndAt,
                              Long newReturnStoreId, Long planVersionId) {
        return modify(original, vehicle, newStartAt, newEndAt, newReturnStoreId, planVersionId, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ChangeQuote modify(Quote original, Vehicle vehicle, OffsetDateTime newStartAt, OffsetDateTime newEndAt,
                              Long newReturnStoreId, Long planVersionId, Long userId) {
        if (original == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_ORIGINAL_QUOTE");
        OffsetDateTime start = slot(newStartAt);
        OffsetDateTime end = slot(newEndAt);
        checkDuration(start, end);
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long current = location(vehicle.id());
        long from = original.pickupStoreId() == null ? current : original.pickupStoreId();
        if (current != from) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        long to = newReturnStoreId == null ? (original.returnStoreId() == null ? from : original.returnStoreId())
                : newReturnStoreId;
        requireBusinessHours(from, start);
        requireBusinessHours(to, end);
        BigDecimal relocation = fee(from, to);
        var version = latest(true);
        // 修改行程保留所选方案；原方案已停用且未重新选择时拒绝，由用户重新确认。
        Plan plan = planVersionId != null ? plan(planVersionId)
                : original.protectionPlanId() == null ? null : plan(original.protectionPlanId());
        Quote next = calculateSegment(vehicle, start, end, rate(version), plan, from, to, relocation, true, "RENT");
        next = applyDeposit(next, userId, start.atZoneSameInstant(BEIJING).toLocalDate(),
                end.atZoneSameInstant(BEIJING).toLocalDate(), gearbox(vehicle.id()));
        return result("MODIFY", String.valueOf(version.versionNo()), original, next, new BigDecimal(next.payable()),
                new BigDecimal(next.payable()).subtract(new BigDecimal(original.payable())), next.items());
    }

    /**
     * 续租预览：从原约定归还时刻另起一段，只对新增时段计租金与保障费，
     * 沿用成交计价版本与保障版本，不重复收整备费和原异地费。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChangeQuote extend(Quote original, Vehicle vehicle, OffsetDateTime originalEndAt, OffsetDateTime newEndAt) {
        if (original == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_ORIGINAL_QUOTE");
        if (!"LISTED".equals(vehicle.status())) throw new ResponseStatusException(CONFLICT, "VEHICLE_UNAVAILABLE");
        OffsetDateTime fromTime = slot(originalEndAt);
        OffsetDateTime toTime = slot(newEndAt);
        if (!toTime.isAfter(fromTime)) throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        checkDuration(fromTime, toTime);
        long pickup = original.pickupStoreId() == null ? original.returnStoreId() : original.pickupStoreId();
        long destination = original.returnStoreId() == null ? pickup : original.returnStoreId();
        requireBusinessHours(destination, toTime);
        Rate rate;
        try {
            rate = rateOf(original.ruleVersion());
        } catch (ResponseStatusException e) {
            throw new ResponseStatusException(CONFLICT, "PRICING_UNAVAILABLE");
        }
        Plan plan = original.protectionPlanId() == null ? null : planVersion(original.protectionPlanId());
        Quote increment = calculateSegment(vehicle, fromTime, toTime, rate, plan, pickup, destination,
                BigDecimal.ZERO.setScale(2), false, "EXTEND");
        BigDecimal delta = new BigDecimal(increment.payable());
        BigDecimal newTotal = new BigDecimal(original.payable()).add(delta);
        List<Item> after = mergedItems(original.items(), increment.items());
        return result("EXTEND", original.ruleVersion(), original, increment, newTotal, delta, after);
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

    public List<Rate> rateHistory() {
        return db.sql("""
                SELECT id,version_no,weekend_rate,tiers,hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee
                  FROM pricing_version ORDER BY version_no DESC
                """).query(Version.class).list().stream().map(this::rate).toList();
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

    /** 时分订单报价：完整 24 小时段按该段起点星期取日价，尾段按开始小时计并封顶该段日价。 */
    static Quote calculateAt(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt, Rate rate, Plan plan,
                             long pickup, long destination, BigDecimal relocation) {
        return calculateSegment(vehicle, startAt, endAt, rate, plan, pickup, destination, relocation, true, "RENT");
    }

    /**
     * A1 原有测试与调用方使用的静态时分入口签名，保留兼容；
     * 统一委托给 B 的分段算法，非法时长/非半小时边界按 A 约定返回 INVALID_TIME_RANGE。
     */
    static Quote calculateTimed(Vehicle vehicle, Instant start, Instant end, Rate rate, Plan plan,
                                long pickup, long destination, BigDecimal relocation) {
        if (start == null || end == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        long totalMinutes = Duration.between(start, end).toMinutes();
        if (totalMinutes < 30 || totalMinutes > MAX_MINUTES || totalMinutes % 30 != 0
                || start.getNano() != 0 || end.getNano() != 0
                || start.getEpochSecond() % 1800 != 0 || end.getEpochSecond() % 1800 != 0) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TIME_RANGE");
        }
        OffsetDateTime startAt = start.atZone(BEIJING).toOffsetDateTime();
        OffsetDateTime endAt = end.atZone(BEIJING).toOffsetDateTime();
        return calculateSegment(vehicle, startAt, endAt, rate, plan, pickup, destination, relocation, true, "RENT");
    }

    /**
     * 时分/续租共用的分段算法。prep 为 true 时收一次整备费；续租段 prep=false 且 relocation=0。
     * 折扣只作用于完整日租金，且各段独立按完整日数取长租档位。
     */
    private static Quote calculateSegment(Vehicle vehicle, OffsetDateTime startAt, OffsetDateTime endAt, Rate rate,
                                          Plan plan, long pickup, long destination, BigDecimal relocation,
                                          boolean prep, String kind) {
        OffsetDateTime start = startAt.atZoneSameInstant(BEIJING).toOffsetDateTime();
        OffsetDateTime end = endAt.atZoneSameInstant(BEIJING).toOffsetDateTime();
        long totalMinutes = Duration.between(start, end).toMinutes();
        int fullDays = (int) (totalMinutes / 1440);
        long tailMinutes = totalMinutes % 1440;
        BigDecimal weekday = vehicle.dailyPrice().setScale(2, RoundingMode.HALF_UP);
        BigDecimal weekend = weekday.multiply(rate.weekendRate()).setScale(2, RoundingMode.HALF_UP);
        List<String> amounts = new ArrayList<>();
        int weekdayDays = 0;
        int weekendDays = 0;
        BigDecimal subtotal = BigDecimal.ZERO.setScale(2);
        for (int i = 0; i < fullDays; i++) {
            DayOfWeek day = start.plusDays(i).getDayOfWeek();
            if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
                weekendDays++;
                amounts.add(weekend.toPlainString());
                subtotal = subtotal.add(weekend);
            } else {
                weekdayDays++;
                amounts.add(weekday.toPlainString());
                subtotal = subtotal.add(weekday);
            }
        }
        Tier tier = Arrays.stream(rate.tiers()).filter(t -> t.minDays() <= fullDays)
                .max(Comparator.comparingInt(Tier::minDays)).orElse(new Tier(0, BigDecimal.ONE));
        BigDecimal rent = subtotal.multiply(tier.rate()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = subtotal.subtract(rent).setScale(2, RoundingMode.HALF_UP);

        BigDecimal tailAmount = BigDecimal.ZERO.setScale(2);
        int tailHours = 0;
        boolean capped = false;
        if (tailMinutes > 0) {
            DayOfWeek tailDay = start.plusDays(fullDays).getDayOfWeek();
            BigDecimal dayPrice = tailDay == DayOfWeek.SATURDAY || tailDay == DayOfWeek.SUNDAY ? weekend : weekday;
            tailHours = (int) ((tailMinutes + 59) / 60);
            BigDecimal raw = rate.hourRate().multiply(BigDecimal.valueOf(tailHours)).setScale(2, RoundingMode.HALF_UP);
            capped = raw.compareTo(dayPrice) > 0;
            tailAmount = capped ? dayPrice : raw;
        }
        int protectionDays = (int) ((totalMinutes + 1439) / 1440);
        BigDecimal protection = plan == null ? BigDecimal.ZERO.setScale(2)
                : plan.dailyFee().multiply(BigDecimal.valueOf(protectionDays)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal prepFee = prep ? rate.prepFee().setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO.setScale(2);
        BigDecimal payable = rent.add(tailAmount).add(protection).add(prepFee).add(relocation)
                .setScale(2, RoundingMode.HALF_UP);

        List<Item> items = new ArrayList<>();
        if (weekdayDays > 0) {
            items.add(new Item("DAY_RENT", prep ? "工作日日租（每 24 小时）" : "续租工作日日租（每 24 小时）",
                    String.valueOf(weekdayDays), weekday.toPlainString(),
                    weekday.multiply(BigDecimal.valueOf(weekdayDays)).toPlainString()));
        }
        if (weekendDays > 0) {
            items.add(new Item("WEEKEND_RENT", (prep ? "周末日租" : "续租周末日租")
                    + "（系数 " + rate.weekendRate().toPlainString() + "）", String.valueOf(weekendDays),
                    weekend.toPlainString(), weekend.multiply(BigDecimal.valueOf(weekendDays)).toPlainString()));
        }
        if (discount.signum() > 0) {
            String fold = tier.rate().multiply(BigDecimal.TEN).stripTrailingZeros().toPlainString();
            items.add(new Item("TIER_DISCOUNT", "长租优惠（满 " + tier.minDays() + " 天 " + fold + " 折）", "1",
                    "-" + discount.toPlainString(), "-" + discount.toPlainString()));
        }
        if (tailMinutes > 0) {
            if (capped) {
                items.add(new Item("TAIL_HOURS", "尾段小时费（" + tailHours + " 小时 × "
                        + rate.hourRate().toPlainString() + "，最高按该段日价 " + tailAmount.toPlainString() + "）",
                        "1", tailAmount.toPlainString(), tailAmount.toPlainString()));
            } else {
                items.add(new Item("TAIL_HOURS", "尾段小时费（不足 24 小时按开始小时计）", String.valueOf(tailHours),
                        rate.hourRate().toPlainString(), tailAmount.toPlainString()));
            }
        }
        if (plan != null) {
            items.add(new Item("PROTECTION", "保障 · " + plan.name(), String.valueOf(protectionDays),
                    plan.dailyFee().toPlainString(), protection.toPlainString()));
        }
        if (prepFee.signum() > 0) {
            items.add(new Item("PREP_FEE", "整备费（每单一次）", "1", prepFee.toPlainString(), prepFee.toPlainString()));
        }
        if (relocation.signum() > 0) {
            items.add(new Item("RELOCATION", "异地还车费", "1", relocation.toPlainString(), relocation.toPlainString()));
        }

        String material = List.of(kind, vehicle.id(), start.toInstant().toString(), end.toInstant().toString(),
                vehicle.dailyPrice().stripTrailingZeros().toPlainString(), rate.versionNo(), amounts,
                tier.minDays(), tier.rate().stripTrailingZeros().toPlainString(), pickup, destination,
                relocation.stripTrailingZeros().toPlainString(), prepFee.stripTrailingZeros().toPlainString(),
                rate.hourRate().stripTrailingZeros().toPlainString(), rate.graceMinutes(), rate.prepMinutes(),
                plan == null ? 0L : plan.id(), items, payable.stripTrailingZeros().toPlainString()).toString();
        return new Quote(String.valueOf(rate.versionNo()), fingerprint(material), amounts, subtotal.toPlainString(),
                discount.toPlainString(), payable.toPlainString(), vehicle.dailyPrice().toPlainString(),
                tier.minDays(), tier.rate().toPlainString(), pickup, destination, relocation.toPlainString(),
                items, payable.toPlainString(), null,
                plan == null ? null : plan.id(), plan == null ? null : plan.name(), plan == null ? null : plan.terms());
    }

    /**
     * 超时费：晚于约定归还时刻先扣一次宽限期，再按每开始一小时计费；每满一个 24 小时周期封顶一份成交基础日租。
     * 由 D 在结算时按成交快照调用，B 不直接改订单或账单。
     */
    public static BigDecimal overdueFee(BigDecimal dailyPrice, Rate rate, Duration late) {
        BigDecimal zero = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        if (late == null || late.isZero() || late.isNegative()) return zero;
        long seconds = late.getSeconds() + (late.getNano() > 0 ? 1 : 0);
        long chargeable = seconds - rate.graceMinutes() * 60L;
        if (chargeable <= 0) return zero;
        long hours = (chargeable + 3599) / 3600;
        BigDecimal raw = rate.overdueHourRate().multiply(BigDecimal.valueOf(hours)).setScale(2, RoundingMode.HALF_UP);
        long periods = (seconds + 86399) / 86400;
        BigDecimal cap = dailyPrice.multiply(BigDecimal.valueOf(periods)).setScale(2, RoundingMode.HALF_UP);
        return raw.min(cap).setScale(2, RoundingMode.HALF_UP);
    }

    /** 按成交计价版本计算超时费，供 D 的还车结算直接调用。 */
    public BigDecimal overdueFee(String ruleVersion, BigDecimal dailyPrice, OffsetDateTime agreedEnd,
                                 OffsetDateTime actualReturn) {
        return overdueFee(dailyPrice, rateOf(ruleVersion), Duration.between(agreedEnd, actualReturn));
    }

    /**
     * 提前归还重算：沿用原成交日价、计价版本、保障方案、还车店和异地费，按实际租期重新计算租金/保障/整备；
     * 已享受的套餐和优惠券绝对抵扣额保留（套餐不再满足完整日门槛时取消，抵扣不超过实际可折租金）。
     * 仅用于用户申请的提前还车退款，调用方仍负责比较原价并封顶，不会因重算向用户多收。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote earlyReturnQuote(Quote original, Instant startAt, Instant actualReturn) {
        return earlyReturnQuote(original, startAt, actualReturn, new BigDecimal(original.relocationFee()));
    }

    /** 改店后按订单最后确认的异地费重算；原成交报价快照保持不变，费用差额另行结算。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote earlyReturnQuote(Quote original, Instant startAt, Instant actualReturn, BigDecimal relocationFee) {
        Rate rate = rateOf(original.ruleVersion());
        Plan plan = original.protectionPlanId() == null ? null : planVersion(original.protectionPlanId());
        Vehicle vehicle = snapshotVehicle(original);
        long pickup = original.pickupStoreId() == null ? 0L : original.pickupStoreId();
        long destination = original.returnStoreId() == null ? pickup : original.returnStoreId();
        OffsetDateTime from = startAt.atZone(BEIJING).toOffsetDateTime();
        OffsetDateTime to = actualReturn.atZone(BEIJING).toOffsetDateTime();
        // 归还时刻的秒数不足一分钟按已经开始的小时计，和 T16 尾段向上取整口径一致。
        to = to.plusSeconds(59).truncatedTo(ChronoUnit.MINUTES);
        if (to.isBefore(from)) to = from;
        Quote base = calculateSegment(vehicle, from, to, rate, plan, pickup, destination,
                relocationFee, true, "RENT");
        return retainOriginalDiscounts(original, base);
    }

    /** 自然日旧单的提前归还重算；提前当日归仍至少计一日。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote earlyReturnQuote(Quote original, LocalDate startDate, LocalDate actualReturnDate) {
        return earlyReturnQuote(original, startDate, actualReturnDate, new BigDecimal(original.relocationFee()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Quote earlyReturnQuote(Quote original, LocalDate startDate, LocalDate actualReturnDate,
                                  BigDecimal relocationFee) {
        Rate rate = rateOf(original.ruleVersion());
        Plan plan = original.protectionPlanId() == null ? null : planVersion(original.protectionPlanId());
        Vehicle vehicle = snapshotVehicle(original);
        long pickup = original.pickupStoreId() == null ? 0L : original.pickupStoreId();
        long destination = original.returnStoreId() == null ? pickup : original.returnStoreId();
        LocalDate end = actualReturnDate.isBefore(startDate.plusDays(1)) ? startDate.plusDays(1) : actualReturnDate;
        Quote base = calculate(vehicle, startDate, end, rate, plan, pickup, destination,
                relocationFee);
        return retainOriginalDiscounts(original, base);
    }

    /**
     * 续租新增时段的提前归还重算。续租从上次约定归还时刻起独立分段，不重新套用首段或跨段合并后的长租档位；
     * 该段未重复享受套餐/优惠券，故只按原成交日价、计价版本和保障方案计算实际使用部分。
     */
    public Quote earlyRenewalQuote(Quote original, Instant startAt, Instant actualReturn) {
        return earlyRenewalQuote(original, rateOf(original.ruleVersion()),
                original.protectionPlanId() == null ? null : planVersion(original.protectionPlanId()),
                startAt, actualReturn);
    }

    static Quote earlyRenewalQuote(Quote original, Rate rate, Plan plan, Instant startAt, Instant actualReturn) {
        Vehicle vehicle = snapshotVehicle(original);
        OffsetDateTime from = startAt.atZone(BEIJING).toOffsetDateTime();
        OffsetDateTime to = actualReturn.atZone(BEIJING).toOffsetDateTime();
        // 与普通时分尾段相同：不足一分钟按已经开始的小时向上取整，续租段不收整备费。
        to = to.plusSeconds(59).truncatedTo(ChronoUnit.MINUTES);
        if (to.isBefore(from)) to = from;
        return calculateSegment(vehicle, from, to, rate, plan, 0L, 0L,
                BigDecimal.ZERO.setScale(2), false, "EXTEND");
    }

    private static Vehicle snapshotVehicle(Quote quote) {
        return new Vehicle(0L, null, null, null, new BigDecimal(quote.dailyPrice()), "LISTED");
    }

    private static Quote retainOriginalDiscounts(Quote original, Quote base) {
        BigDecimal packageSaving = itemSaving(original, "PACKAGE_DISCOUNT");
        if (packageSaving.signum() > 0 && original.packageTerms() != null) {
            int fullDays = base.dailyAmounts() == null ? 0 : base.dailyAmounts().size();
            if (fullDays < original.packageTerms().minDays()) packageSaving = BigDecimal.ZERO;
        }
        BigDecimal couponSaving = itemSaving(original, "COUPON_DISCOUNT");
        BigDecimal pointsSaving = itemSaving(original, "POINTS_DISCOUNT");
        BigDecimal rent = new BigDecimal(base.subtotal()).subtract(new BigDecimal(base.discount()))
                .add(itemAmount(base, "TAIL_HOURS"));
        BigDecimal appliedPackage = packageSaving.min(rent.max(BigDecimal.ZERO)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal availableForCoupon = rent.subtract(appliedPackage).max(BigDecimal.ZERO);
        BigDecimal appliedCoupon = couponSaving.min(availableForCoupon).setScale(2, RoundingMode.HALF_UP);
        BigDecimal availableForPoints = availableForCoupon.subtract(appliedCoupon).max(BigDecimal.ZERO);
        BigDecimal appliedPoints = pointsSaving.min(availableForPoints).setScale(2, RoundingMode.HALF_UP);
        if (appliedPackage.signum() == 0 && appliedCoupon.signum() == 0 && appliedPoints.signum() == 0) return base;
        List<Item> items = new ArrayList<>(base.items() == null ? List.of() : base.items());
        if (appliedPackage.signum() > 0) {
            Item saved = itemOf(original, "PACKAGE_DISCOUNT");
            String label = saved == null ? "套餐优惠" : saved.label();
            items.add(new Item("PACKAGE_DISCOUNT", label, "1", "-" + appliedPackage.toPlainString(),
                    "-" + appliedPackage.toPlainString()));
        }
        if (appliedCoupon.signum() > 0) {
            Item saved = itemOf(original, "COUPON_DISCOUNT");
            String label = saved == null ? "优惠券" : saved.label();
            items.add(new Item("COUPON_DISCOUNT", label, "1", "-" + appliedCoupon.toPlainString(),
                    "-" + appliedCoupon.toPlainString()));
        }
        if (appliedPoints.signum() > 0) {
            Item saved = itemOf(original, "POINTS_DISCOUNT");
            String label = saved == null ? "积分抵扣" : saved.label();
            items.add(new Item("POINTS_DISCOUNT", label, "1", "-" + appliedPoints.toPlainString(),
                    "-" + appliedPoints.toPlainString()));
        }
        BigDecimal discount = new BigDecimal(base.discount()).add(appliedPackage).add(appliedCoupon).add(appliedPoints)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = new BigDecimal(base.payable()).subtract(appliedPackage).subtract(appliedCoupon)
                .subtract(appliedPoints)
                .max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        String fingerprint = fingerprint(base.quoteFingerprint() + "|EARLY:" + appliedPackage.toPlainString()
                + ":" + appliedCoupon.toPlainString() + ":" + appliedPoints.toPlainString());
        return new Quote(base.ruleVersion(), fingerprint, base.dailyAmounts(), base.subtotal(), discount.toPlainString(),
                total.toPlainString(), base.dailyPrice(), base.minDays(), base.rate(), base.pickupStoreId(),
                base.returnStoreId(), base.relocationFee(), items, total.toPlainString(), base.deposit(),
                base.protectionPlanId(), base.protectionPlan(), base.protectionTerms(), base.packageTerms(),
                original.usedPoints(), original.usedPoints() == null ? null : appliedPoints.toPlainString());
    }

    private static BigDecimal itemSaving(Quote quote, String code) {
        if (quote.items() == null) return BigDecimal.ZERO;
        return quote.items().stream().filter(item -> code.equals(item.code()))
                .map(item -> new BigDecimal(item.amount()).abs())
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
    }

    private static Item itemOf(Quote quote, String code) {
        return quote.items() == null ? null : quote.items().stream()
                .filter(item -> code.equals(item.code())).findFirst().orElse(null);
    }

    private static BigDecimal itemAmount(Quote quote, String code) {
        if (quote.items() == null) return BigDecimal.ZERO;
        return quote.items().stream().filter(item -> code.equals(item.code()))
                .map(item -> new BigDecimal(item.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * T18/T19 押金：违章押金 500 元/单始终冻结；车辆押金 2,000 元仅在 C 的模拟免押资格生效时标记免押。
     * 报价的 deposit 返回本次应冻结的押金合计（未免押 2,500.00，免押 500.00），押金单列不计入应付。
     * 是否免押按租期结束日仍在有效期内判断，资格变化会同步改变报价指纹。
     */
    public Quote applyDeposit(Quote quote, Long userId, LocalDate throughDate) {
        return applyDeposit(quote, userId, throughDate, "MANUAL");
    }

    public Quote applyDeposit(Quote quote, Long userId, LocalDate throughDate, String gearbox) {
        return applyDeposit(quote, userId, LocalDate.now(clock.withZone(BEIJING)), throughDate, gearbox);
    }

    public Quote applyDeposit(Quote quote, Long userId, LocalDate fromDate, LocalDate throughDate, String gearbox) {
        boolean vehicleWaived = false;
        if (userId != null) {
            vehicleWaived = licenses.eligibility(userId, fromDate, throughDate, DriverLicenseService.requiredClass(gearbox))
                    .depositFreeEligible();
        }
        return withDeposit(quote, vehicleWaived);
    }

    /** 纯函数版本，便于单测与 A 使用已取得的免押标记复算。 */
    public static Quote withDeposit(Quote base, boolean vehicleWaived) {
        BigDecimal vehicle = vehicleWaived ? BigDecimal.ZERO.setScale(2) : VEHICLE_DEPOSIT.setScale(2);
        BigDecimal total = TRAFFIC_DEPOSIT.add(vehicle).setScale(2, RoundingMode.HALF_UP);
        String material = base.quoteFingerprint() + "|DEPOSIT|" + (vehicleWaived ? "WAIVED" : "FROZEN")
                + "|" + total.toPlainString();
        return new Quote(base.ruleVersion(), fingerprint(material), base.dailyAmounts(), base.subtotal(),
                base.discount(), base.total(), base.dailyPrice(), base.minDays(), base.rate(),
                base.pickupStoreId(), base.returnStoreId(), base.relocationFee(), base.items(), base.payable(),
                total.toPlainString(), base.protectionPlanId(), base.protectionPlan(), base.protectionTerms(),
                base.packageTerms(), base.usedPoints(), base.pointsDiscount());
    }

    private ChangeQuote result(String kind, String ruleVersion, Quote original, Quote next, BigDecimal newTotal,
                               BigDecimal delta, List<Item> afterItems) {
        List<Item> after = afterItems == null ? List.of() : afterItems;
        return new ChangeQuote(kind, ruleVersion, validUntil(), original, next,
                delta.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                newTotal.setScale(2, RoundingMode.HALF_UP).toPlainString(), diffItems(
                        original.items() == null ? List.of() : original.items(), after));
    }

    public static List<ChangeLine> quoteDifference(Quote before, Quote after) {
        return diffItems(before.items() == null ? List.of() : before.items(),
                after.items() == null ? List.of() : after.items());
    }

    private static List<ChangeLine> diffItems(List<Item> before, List<Item> after) {
        Map<String, BigDecimal> left = new LinkedHashMap<>();
        Map<String, BigDecimal> right = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        for (Item item : before) {
            left.merge(item.code(), new BigDecimal(item.amount()), BigDecimal::add);
            labels.putIfAbsent(item.code(), item.label());
        }
        for (Item item : after) {
            right.merge(item.code(), new BigDecimal(item.amount()), BigDecimal::add);
            labels.put(item.code(), item.label());
        }
        Set<String> codes = new LinkedHashSet<>(left.keySet());
        codes.addAll(right.keySet());
        List<ChangeLine> lines = new ArrayList<>();
        for (String code : codes) {
            BigDecimal b = left.getOrDefault(code, BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            BigDecimal a = right.getOrDefault(code, BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            BigDecimal delta = a.subtract(b);
            if (delta.signum() != 0) {
                lines.add(new ChangeLine(code, labels.getOrDefault(code, code), b.toPlainString(), a.toPlainString(),
                        delta.toPlainString()));
            }
        }
        return lines;
    }

    /** 续租后的全部费用分项视图：原分项 + 增量分项按编码合并，用于展示改前/改后对比。 */
    private static List<Item> mergedItems(List<Item> original, List<Item> increment) {
        Map<String, BigDecimal> sums = new LinkedHashMap<>();
        Map<String, Item> source = new LinkedHashMap<>();
        for (Item item : original) {
            sums.merge(item.code(), new BigDecimal(item.amount()), BigDecimal::add);
            source.putIfAbsent(item.code(), item);
        }
        for (Item item : increment) {
            sums.merge(item.code(), new BigDecimal(item.amount()), BigDecimal::add);
            source.putIfAbsent(item.code(), item);
        }
        List<Item> merged = new ArrayList<>();
        for (var entry : sums.entrySet()) {
            Item base = source.get(entry.getKey());
            String amount = entry.getValue().setScale(2, RoundingMode.HALF_UP).toPlainString();
            merged.add(new Item(entry.getKey(), base.label(), "1", amount, amount));
        }
        return merged;
    }

    private String validUntil() {
        return ZonedDateTime.now(clock).withZoneSameInstant(BEIJING).plus(CHANGE_QUOTE_TTL)
                .toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static OffsetDateTime slot(OffsetDateTime value) {
        if (value == null) throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        OffsetDateTime local = value.atZoneSameInstant(BEIJING).toOffsetDateTime();
        if (local.getMinute() % 30 != 0 || local.getSecond() != 0 || local.getNano() != 0) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
        return local;
    }

    private static void checkDuration(OffsetDateTime start, OffsetDateTime end) {
        Duration duration = Duration.between(start, end);
        long minutes = duration.toMinutes();
        if (duration.getSeconds() % 60 != 0 || duration.getNano() != 0 || minutes < 30 || minutes > MAX_MINUTES) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_DATES");
        }
    }

    private void requireBusinessHours(long storeId, OffsetDateTime time) {
        int[] hours = db.sql("SELECT open_hour,close_hour FROM store WHERE id=?").param(storeId)
                .query((rs, n) -> new int[]{rs.getInt(1), rs.getInt(2)}).optional()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "INVALID_STORE"));
        LocalDateTime local = time.atZoneSameInstant(BEIJING).toLocalDateTime();
        int minuteOfDay = local.getHour() * 60 + local.getMinute();
        if (minuteOfDay < hours[0] * 60 || minuteOfDay >= hours[1] * 60) {
            throw new ResponseStatusException(BAD_REQUEST, "OUTSIDE_BUSINESS_HOURS");
        }
    }

    private Version version(int versionNo) {
        return db.sql("""
                SELECT id,version_no,weekend_rate,tiers,hour_rate,overdue_hour_rate,grace_minutes,prep_minutes,prep_fee
                FROM pricing_version WHERE version_no=?
                """).param(versionNo).query(Version.class).optional()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT, "PRICING_UNAVAILABLE"));
    }

    private static String fingerprint(String material) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
