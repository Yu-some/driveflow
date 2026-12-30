package com.driveflow.modules.pricing;

import com.driveflow.modules.pricing.BookingPricing.Plan;
import com.driveflow.modules.pricing.BookingPricing.Rate;
import com.driveflow.modules.pricing.BookingPricing.Tier;
import com.driveflow.modules.pricing.BookingPricing.Vehicle;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/** T16/T17/T19 算例：整日、跨周末、不足一天、尾段封顶、保障、续租增量与超时边界。 */
class TimePricingTest {
    private static Rate rate() {
        return new Rate(3, new BigDecimal("1.20"),
                new Tier[]{new Tier(3, new BigDecimal("0.95")), new Tier(7, new BigDecimal("0.90")),
                        new Tier(30, new BigDecimal("0.80"))},
                new BigDecimal("20.00"), new BigDecimal("20.00"), 30, 30, new BigDecimal("20.00"));
    }

    private static Vehicle car(String daily) {
        return new Vehicle(101, "TEST001", "远山", "青屿 S7", new BigDecimal(daily), "LISTED");
    }

    private static Plan plan(String code, String fee) {
        return new Plan("PREMIUM".equals(code) ? 10 : 9, code, "PREMIUM".equals(code) ? "优享保障" : "基础保障",
                new BigDecimal(fee), new BigDecimal("2000.00"), "车损免赔 2,000 元");
    }

    private static OffsetDateTime at(String text) {
        return OffsetDateTime.parse(text);
    }

    private static BigDecimal sum(BookingPricing.Quote quote) {
        return quote.items().stream().map(item -> new BigDecimal(item.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2);
    }

    private static String item(BookingPricing.Quote quote, String code) {
        return quote.items().stream().filter(i -> i.code().equals(code)).findFirst()
                .map(BookingPricing.Item::amount).orElse(null);
    }

    @Test
    void t19JointSampleRecomputesTo1255And1375() {
        var start = at("2026-06-01T10:00:00+08:00");
        var end = at("2026-06-04T12:30:00+08:00");
        var basic = BookingPricing.calculateAt(car("300.00"), start, end, rate(), plan("BASIC", "30.00"),
                1, 4, new BigDecimal("200.00"));
        assertEquals("900.00", basic.subtotal());
        assertEquals("45.00", basic.discount());
        assertEquals("900.00", item(basic, "DAY_RENT"));
        assertEquals("-45.00", item(basic, "TIER_DISCOUNT"));
        assertEquals("60.00", item(basic, "TAIL_HOURS"));
        assertEquals("120.00", item(basic, "PROTECTION"));
        assertEquals("20.00", item(basic, "PREP_FEE"));
        assertEquals("200.00", item(basic, "RELOCATION"));
        assertEquals("1255.00", basic.payable());
        assertEquals(sum(basic).toPlainString(), basic.payable());
        assertEquals("3", basic.ruleVersion());
        assertEquals(3, basic.dailyAmounts().size());
        assertEquals("300.00", basic.dailyAmounts().get(0));
        assertEquals(1, basic.items().stream().filter(i -> i.code().equals("PREP_FEE")).count());

        var premium = BookingPricing.calculateAt(car("300.00"), start, end, rate(), plan("PREMIUM", "60.00"),
                1, 4, new BigDecimal("200.00"));
        assertEquals("240.00", item(premium, "PROTECTION"));
        assertEquals("1375.00", premium.payable());
        assertNotEquals(basic.quoteFingerprint(), premium.quoteFingerprint());
    }

    @Test
    void sameDayFiveHoursUsesHourRateAndOneProtectionDay() {
        var quote = BookingPricing.calculateAt(car("300.00"), at("2026-06-06T10:00:00+08:00"),
                at("2026-06-06T15:00:00+08:00"), rate(), plan("BASIC", "30.00"), 1, 1, new BigDecimal("0.00"));
        assertEquals("0.00", quote.subtotal());
        assertEquals("0.00", quote.discount());
        assertTrue(quote.dailyAmounts().isEmpty());
        assertEquals("100.00", item(quote, "TAIL_HOURS"));
        assertEquals("30.00", item(quote, "PROTECTION"));
        assertEquals("20.00", item(quote, "PREP_FEE"));
        assertEquals("150.00", quote.payable());
        assertEquals(sum(quote).toPlainString(), quote.payable());
        assertNull(item(quote, "TIER_DISCOUNT"));
    }

    @Test
    void weekendDaysUseWeekendPriceBySegmentStartWeekday() {
        var quote = BookingPricing.calculateAt(car("300.00"), at("2026-06-05T10:00:00+08:00"),
                at("2026-06-08T10:00:00+08:00"), rate(), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("1020.00", quote.subtotal());
        assertEquals("51.00", quote.discount());
        assertEquals("300.00", item(quote, "DAY_RENT"));
        assertEquals("720.00", item(quote, "WEEKEND_RENT"));
        assertEquals("969.00", new BigDecimal(quote.payable()).subtract(new BigDecimal("20.00")).toPlainString());
        assertEquals("989.00", quote.payable());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void tailIsCappedByThatSegmentDailyPrice() {
        var quote = BookingPricing.calculateAt(car("300.00"), at("2026-06-06T10:00:00+08:00"),
                at("2026-06-07T08:00:00+08:00"), rate(), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("360.00", item(quote, "TAIL_HOURS"));
        assertEquals("380.00", quote.payable());
        var capped = quote.items().stream().filter(i -> i.code().equals("TAIL_HOURS")).findFirst().orElseThrow();
        assertEquals("1", capped.quantity());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void longRentalDiscountAppliesOnlyToFullDays() {
        var quote = BookingPricing.calculateAt(car("300.00"), at("2026-06-01T10:00:00+08:00"),
                at("2026-06-08T10:00:00+08:00"), rate(), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("2220.00", quote.subtotal());
        assertEquals("222.00", quote.discount());
        assertEquals("2018.00", quote.payable());
        assertEquals(0, quote.items().stream().filter(i -> i.code().equals("TAIL_HOURS")).count());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void earlyReturnAfterRenewalKeepsEachSegmentTier() {
        var start = at("2026-06-01T10:00:00+08:00");       // 周一
        var renewedAt = at("2026-06-07T10:00:00+08:00");   // 周日，首段 6 天
        var renewedEnd = at("2026-06-09T10:00:00+08:00"); // 续租到周二
        var actualReturn = at("2026-06-08T10:00:00+08:00");
        var initial = BookingPricing.calculateAt(car("300.00"), start, renewedAt, rate(), null, 1, 1,
                new BigDecimal("0.00"));
        assertEquals("1787.00", initial.payable());
        var fullRenewal = BookingPricing.earlyRenewalQuote(initial, rate(), null,
                renewedAt.toInstant(), renewedEnd.toInstant());
        assertEquals("660.00", fullRenewal.payable());
        var usedRenewal = BookingPricing.earlyRenewalQuote(initial, rate(), null,
                renewedAt.toInstant(), actualReturn.toInstant());
        assertEquals("360.00", usedRenewal.payable());
        assertEquals("2147.00", new BigDecimal(initial.payable()).add(new BigDecimal(usedRenewal.payable())).toPlainString());

        // 把续租后的实际 7 天合并成单段会错误触发 9 折，只应收 2018，进而多退 129。
        var wrongCombined = BookingPricing.calculateAt(car("300.00"), start, actualReturn, rate(), null, 1, 1,
                new BigDecimal("0.00"));
        assertEquals("2018.00", wrongCombined.payable());
    }

    @Test
    void protectionCountsEveryStarted24Hours() {
        var quote = BookingPricing.calculateAt(car("300.00"), at("2026-06-01T10:00:00+08:00"),
                at("2026-06-02T10:30:00+08:00"), rate(), plan("BASIC", "30.00"), 1, 1, new BigDecimal("0.00"));
        var protection = quote.items().stream().filter(i -> i.code().equals("PROTECTION")).findFirst().orElseThrow();
        assertEquals("2", protection.quantity());
        assertEquals("60.00", protection.amount());
        assertEquals(1, quote.dailyAmounts().size());
        assertEquals("20.00", item(quote, "TAIL_HOURS"));
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void offsetTimesAreNormalizedToBeijing() {
        var utcStart = at("2026-06-01T02:00:00Z");
        var utcEnd = at("2026-06-04T04:30:00Z");
        var beijing = BookingPricing.calculateAt(car("300.00"), at("2026-06-01T10:00:00+08:00"),
                at("2026-06-04T12:30:00+08:00"), rate(), null, 1, 1, new BigDecimal("0.00"));
        var utc = BookingPricing.calculateAt(car("300.00"), utcStart, utcEnd, rate(), null, 1, 1,
                new BigDecimal("0.00"));
        assertEquals(beijing.quoteFingerprint(), utc.quoteFingerprint());
        assertEquals(beijing.payable(), utc.payable());
    }

    @Test
    void overdueGraceAndHourlyBoundaries() {
        var agreed = at("2026-06-04T12:00:00+08:00");
        assertEquals("0.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ZERO).toPlainString());
        assertEquals("0.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofMinutes(30)).toPlainString());
        assertEquals("20.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofMinutes(31)).toPlainString());
        assertEquals("20.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofMinutes(90)).toPlainString());
        assertEquals("40.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofMinutes(91)).toPlainString());
    }

    @Test
    void overdueIsCappedPerStarted24HourPeriod() {
        assertEquals("300.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofHours(24)).toPlainString());
        assertEquals("500.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofHours(25)).toPlainString());
        assertEquals("600.00", BookingPricing.overdueFee(new BigDecimal("300.00"), rate(), Duration.ofHours(48)).toPlainString());
    }

    @Test
    void depositIsTrafficPlusVehicleUnlessDepositFree() {
        var base = BookingPricing.calculateAt(car("300.00"), at("2026-06-01T10:00:00+08:00"),
                at("2026-06-04T12:30:00+08:00"), rate(), null, 1, 1, new BigDecimal("0.00"));
        var frozen = BookingPricing.withDeposit(base, false);
        assertEquals("2500.00", frozen.deposit());
        assertEquals(base.payable(), frozen.payable());
        assertEquals(base.items(), frozen.items());
        assertNotEquals(base.quoteFingerprint(), frozen.quoteFingerprint());
        var waived = BookingPricing.withDeposit(base, true);
        assertEquals("500.00", waived.deposit());
        assertEquals(base.payable(), waived.payable());
        assertNotEquals(frozen.quoteFingerprint(), waived.quoteFingerprint());
        assertEquals("2500.00", BookingPricing.TRAFFIC_DEPOSIT.add(BookingPricing.VEHICLE_DEPOSIT).toPlainString());
    }
}
