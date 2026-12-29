package com.driveflow.modules.pricing;

import com.driveflow.modules.pricing.BookingPricing.Plan;
import com.driveflow.modules.pricing.BookingPricing.Rate;
import com.driveflow.modules.pricing.BookingPricing.Tier;
import com.driveflow.modules.pricing.BookingPricing.Vehicle;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PricingRuleValidationTest {
    private static void rejected(BigDecimal weekend, List<Tier> tiers) {
        rejected(new PricingRules.Input(weekend, tiers));
    }

    private static void rejected(PricingRules.Input input) {
        var blocked = assertThrows(ResponseStatusException.class, () -> PricingRules.validated(input));
        assertEquals(400, blocked.getStatusCode().value());
        assertEquals("INVALID_RULE", blocked.getReason());
    }

    private static Tier tier(int days, String rate) {
        return new Tier(days, new BigDecimal(rate));
    }

    private static Rate rate(String weekend, Tier... tiers) {
        return new Rate(3, new BigDecimal(weekend), tiers, new BigDecimal("20.00"), new BigDecimal("20.00"), 30, 30,
                new BigDecimal("20.00"));
    }

    private static Vehicle car(String dailyPrice) {
        return new Vehicle(101, "津A00001", "远山", "青屿 S7", new BigDecimal(dailyPrice), "LISTED");
    }

    private static Plan plan(String fee) {
        return new Plan(9, "BASIC", "基础保障", new BigDecimal(fee), new BigDecimal("2000.00"), "车损免赔 2,000 元");
    }

    private static BigDecimal sum(BookingPricing.Quote quote) {
        return quote.items().stream().map(item -> new BigDecimal(item.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2);
    }

    @Test
    void keepsHitTierOnlyAndOrdersByMinimumDays() {
        var rate = PricingRules.validated(new PricingRules.Input(new BigDecimal("1.20"),
                List.of(tier(30, "0.80"), tier(3, "0.95"), tier(7, "0.90"))));
        assertEquals(List.of(3, 7, 30), Arrays.stream(rate.tiers()).map(Tier::minDays).toList());
    }

    @Test
    void acceptsNoTierAtAll() {
        assertEquals(0, PricingRules.validated(new PricingRules.Input(new BigDecimal("1"), List.of())).tiers().length);
    }

    @Test
    void fillsTimeOfDayDefaultsForOldClients() {
        var rate = PricingRules.validated(new PricingRules.Input(new BigDecimal("1.20"), List.of(tier(7, "0.90"))));
        assertEquals(new BigDecimal("20.00"), rate.hourRate());
        assertEquals(new BigDecimal("20.00"), rate.overdueHourRate());
        assertEquals(30, rate.graceMinutes());
        assertEquals(30, rate.prepMinutes());
        assertEquals(new BigDecimal("20.00"), rate.prepFee());
    }

    @Test
    void rejectsDuplicateOrNonPositiveMinimumDays() {
        rejected(new BigDecimal("1.20"), List.of(tier(7, "0.90"), tier(7, "0.95")));
        rejected(new BigDecimal("1.20"), List.of(tier(0, "0.90")));
    }

    @Test
    void rejectsDiscountOutsideUnitInterval() {
        rejected(new BigDecimal("1.20"), List.of(tier(7, "1.10")));
        rejected(new BigDecimal("1.20"), List.of(tier(7, "0")));
    }

    @Test
    void rejectsWeekendRateOutOfRange() {
        rejected(BigDecimal.ZERO, List.of(tier(7, "0.90")));
        rejected(new BigDecimal("-1.2"), List.of(tier(7, "0.90")));
        rejected(new BigDecimal("10"), List.of(tier(7, "0.90")));
        rejected(new BigDecimal("1.23456"), List.of(tier(7, "0.90")));
    }

    @Test
    void rejectsMissingFields() {
        rejected(null, List.of(tier(7, "0.90")));
        rejected(new BigDecimal("1.2"), null);
    }

    @Test
    void rejectsInvalidTimeOfDayParameters() {
        rejected(new PricingRules.Input(new BigDecimal("1.2"), List.of(), BigDecimal.ZERO, null, null, null, null));
        rejected(new PricingRules.Input(new BigDecimal("1.2"), List.of(), null, new BigDecimal("-1"), null, null, null));
        rejected(new PricingRules.Input(new BigDecimal("1.2"), List.of(), new BigDecimal("1.001"), null, null, null, null));
        rejected(new PricingRules.Input(new BigDecimal("1.2"), List.of(), null, null, -1, null, null));
        rejected(new PricingRules.Input(new BigDecimal("1.2"), List.of(), null, null, null, 1441, null));
        rejected(new PricingRules.Input(new BigDecimal("1.2"), List.of(), null, null, null, null, new BigDecimal("-0.01")));
    }

    @Test
    void sevenDaysAcrossWeekendKeepsOldTotal() {
        var start = LocalDate.of(2026, 6, 1);
        var quote = BookingPricing.calculate(car("300.00"), start, start.plusDays(7),
                rate("1.20", tier(3, "0.95"), tier(7, "0.90")), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("2220.00", quote.subtotal());
        assertEquals("222.00", quote.discount());
        assertEquals("1998.00", quote.total());
        assertEquals("1998.00", quote.payable());
        assertEquals(3, quote.items().size());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void weekendOnlyTripUsesWeekendRate() {
        var friday = LocalDate.of(2026, 6, 5);
        var quote = BookingPricing.calculate(car("300.00"), friday, friday.plusDays(3),
                rate("1.20", tier(3, "0.95")), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("1020.00", quote.subtotal());
        assertEquals("969.00", quote.total());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void protectionIsChargedPerDayAndExcludedFromDiscount() {
        var monday = LocalDate.of(2026, 6, 1);
        var withPlan = BookingPricing.calculate(car("300.00"), monday, monday.plusDays(4),
                rate("1.20", tier(3, "0.95")), plan("30.00"), 1, 1, new BigDecimal("0.00"));
        assertEquals("1200.00", withPlan.subtotal());
        assertEquals("60.00", withPlan.discount());
        assertEquals("120.00", withPlan.items().stream()
                .filter(item -> item.code().equals("PROTECTION")).findFirst().orElseThrow().amount());
        assertEquals("1260.00", withPlan.payable());
        assertEquals("基础保障", withPlan.protectionPlan());
        assertEquals("车损免赔 2,000 元", withPlan.protectionTerms());
        assertEquals(sum(withPlan).toPlainString(), withPlan.payable());

        var without = BookingPricing.calculate(car("300.00"), monday, monday.plusDays(4),
                rate("1.20", tier(3, "0.95")), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("1140.00", without.total());
        assertNotEquals(without.quoteFingerprint(), withPlan.quoteFingerprint());
    }

    @Test
    void relocationIsAddedOnceAfterDiscount() {
        var monday = LocalDate.of(2026, 6, 1);
        var quote = BookingPricing.calculate(car("300.00"), monday, monday.plusDays(4),
                rate("1.20", tier(3, "0.95")), null, 1, 4, new BigDecimal("200.00"));
        assertEquals("1340.00", quote.total());
        assertEquals("200.00", quote.relocationFee());
        assertEquals(1, quote.items().stream().filter(item -> item.code().equals("RELOCATION")).count());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void dailyAmountsKeepPerDayOrder() {
        var saturday = LocalDate.of(2026, 6, 6);
        var quote = BookingPricing.calculate(car("180.00"), saturday, saturday.plusDays(3),
                rate("1.20"), null, 1, 1, new BigDecimal("0.00"));
        assertEquals(List.of("216.00", "216.00", "180.00"), quote.dailyAmounts());
    }

    @Test
    void timedQuoteMatchesBusinessSample() {
        // 周一 10:00 天津取 → 周四 12:30 北京还：3 完整日 900 − 45 + 尾段 3h×20 + 保障 4×30 + 整备 20 + 跨城 200
        var start = Instant.parse("2026-06-01T02:00:00Z");
        var end = Instant.parse("2026-06-04T04:30:00Z");
        var quote = BookingPricing.calculateTimed(car("300.00"), start, end,
                rate("1.20", tier(3, "0.95")), plan("30.00"), 1, 4, new BigDecimal("200.00"));
        assertEquals("900.00", quote.subtotal());
        assertEquals("45.00", quote.discount());
        assertEquals("1255.00", quote.total());
        assertEquals("1255.00", quote.payable());
        assertEquals(3, quote.items().stream().filter(i -> i.code().equals("TAIL_HOURS")).mapToInt(i -> Integer.parseInt(i.quantity())).sum());
        assertEquals("60.00", quote.items().stream().filter(i -> i.code().equals("TAIL_HOURS")).findFirst().orElseThrow().amount());
        assertEquals("120.00", quote.items().stream().filter(i -> i.code().equals("PROTECTION")).findFirst().orElseThrow().amount());
        assertEquals("20.00", quote.items().stream().filter(i -> i.code().equals("PREP_FEE")).findFirst().orElseThrow().amount());
        assertEquals("200.00", quote.items().stream().filter(i -> i.code().equals("RELOCATION")).findFirst().orElseThrow().amount());
        assertEquals(sum(quote).toPlainString(), quote.payable());
        assertEquals(9L, quote.protectionPlanId());
    }

    @Test
    void timedQuoteUnderOneDayChargesStartedHoursPlusPrep() {
        // 周六 10:00–15:00：完整日 0，5 个开始小时 × 20 = 100（未超周六日价 360），保障 30，整备 20
        var start = Instant.parse("2026-06-06T02:00:00Z");
        var end = Instant.parse("2026-06-06T07:00:00Z");
        var quote = BookingPricing.calculateTimed(car("300.00"), start, end,
                rate("1.20", tier(3, "0.95")), plan("30.00"), 1, 1, new BigDecimal("0.00"));
        assertEquals("0.00", quote.subtotal());
        assertEquals("150.00", quote.total());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void timedTailIsCappedAtThatSegmentsDayPrice() {
        // 周六 10:00 → 次日 05:00：19 个开始小时 × 20 = 380，超过周六日价 360，按 360 封顶
        var start = Instant.parse("2026-06-06T02:00:00Z");
        var end = Instant.parse("2026-06-06T21:00:00Z");
        var quote = BookingPricing.calculateTimed(car("300.00"), start, end,
                rate("1.20", tier(3, "0.95")), null, 1, 1, new BigDecimal("0.00"));
        assertEquals("360.00", quote.items().stream().filter(i -> i.code().equals("TAIL_HOURS")).findFirst().orElseThrow().amount());
        // 尾段封顶 360 + 一次性整备 20 = 380。
        assertEquals("380.00", quote.total());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }

    @Test
    void timedQuoteUsesEach24HourBlockStartWeekday() {
        // 周五 10:00 → 周一 10:00：3 完整日，起点依次周五(工作日)、周六、周日
        var start = Instant.parse("2026-06-05T02:00:00Z");
        var end = Instant.parse("2026-06-08T02:00:00Z");
        var quote = BookingPricing.calculateTimed(car("300.00"), start, end,
                rate("1.20", tier(3, "0.95")), null, 1, 1, new BigDecimal("0.00"));
        assertEquals(List.of("300.00", "360.00", "360.00"), quote.dailyAmounts());
        assertEquals("1020.00", quote.subtotal());
        // 时分订单另有一次性整备费 20：969 + 20 = 989。
        assertEquals("989.00", quote.total());
        assertEquals(sum(quote).toPlainString(), quote.payable());
    }
}
