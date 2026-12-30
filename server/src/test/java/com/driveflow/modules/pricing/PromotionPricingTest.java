package com.driveflow.modules.pricing;

import com.driveflow.modules.pricing.BookingPricing.Quote;
import com.driveflow.modules.pricing.BookingPricing.Rate;
import com.driveflow.modules.pricing.BookingPricing.Tier;
import com.driveflow.modules.pricing.BookingPricing.Vehicle;
import com.driveflow.modules.pricing.PromotionPricing.CouponRule;
import com.driveflow.modules.pricing.PromotionPricing.RentalPackage;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** B5：套餐折扣在长租折扣之后、券抵扣之前，逐项可复算。 */
class PromotionPricingTest {
    private static final PromotionPricing ENGINE = new PromotionPricing(null, null);
    private static final List<RentalPackage> PACKAGES = List.of(
            new RentalPackage(1, "WEEK", "周租套餐", 7, new BigDecimal("0.98"), 10, true),
            new RentalPackage(2, "MONTH", "月租套餐", 30, new BigDecimal("0.96"), 20, true));
    private static final List<CouponRule> COUPONS = List.of(
            new CouponRule(1, "NEW100", "新客立减 100 元", "AMOUNT", new BigDecimal("100.00"),
                    new BigDecimal("500.00"), null, 30, true, null, null),
            new CouponRule(2, "RENT95", "租金 95 折券", "RATE", new BigDecimal("0.95"),
                    new BigDecimal("300.00"), new BigDecimal("200.00"), 30, true, null, null));

    private static Quote base() {
        var rate = new Rate(3, new BigDecimal("1.20"),
                new Tier[]{new Tier(3, new BigDecimal("0.95")), new Tier(7, new BigDecimal("0.90")),
                        new Tier(30, new BigDecimal("0.80"))},
                new BigDecimal("20.00"), new BigDecimal("20.00"), 30, 30, new BigDecimal("20.00"));
        return BookingPricing.calculateAt(new Vehicle(101, "T", "远山", "青屿 S7", new BigDecimal("300.00"), "LISTED"),
                OffsetDateTime.parse("2026-06-01T10:00:00+08:00"), OffsetDateTime.parse("2026-06-08T10:00:00+08:00"),
                rate, null, 1, 1, new BigDecimal("0.00"));
    }

    private static String item(Quote quote, String code) {
        return quote.items().stream().filter(i -> i.code().equals(code)).findFirst()
                .map(BookingPricing.Item::amount).orElse(null);
    }

    @Test
    void packageThenCouponAmountStackOnFullDayRent() {
        Quote base = base();
        assertEquals("2018.00", base.payable());
        Quote priced = ENGINE.apply(base, PACKAGES, COUPONS, "WEEK", List.of("NEW100"), "NEW100",
                LocalDateTime.of(2026, 6, 1, 9, 0));
        assertEquals("-39.96", item(priced, "PACKAGE_DISCOUNT"));
        assertEquals("-100.00", item(priced, "COUPON_DISCOUNT"));
        assertEquals("1878.04", priced.payable());
        assertEquals("361.96", priced.discount());
        assertEquals("1878.04", priced.items().stream().map(i -> new BigDecimal(i.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add).toPlainString());
        assertNotEquals(base.quoteFingerprint(), priced.quoteFingerprint());
        assertEquals("2018.00", base.payable());
    }

    @Test
    void rateCouponAppliesAfterPackage() {
        Quote priced = ENGINE.apply(base(), PACKAGES, COUPONS, "WEEK", List.of("RENT95"), "RENT95",
                LocalDateTime.of(2026, 6, 1, 9, 0));
        assertEquals("-97.90", item(priced, "COUPON_DISCOUNT"));
        assertEquals("1880.14", priced.payable());
    }

    @Test
    void packageRequiresEnoughFullDays() {
        var error = assertThrows(ResponseStatusException.class, () -> ENGINE.apply(base(), PACKAGES, COUPONS,
                "MONTH", List.of(), null, LocalDateTime.of(2026, 6, 1, 9, 0)));
        assertEquals("PACKAGE_NOT_ELIGIBLE", error.getReason());
    }

    @Test
    void ineligibleCouponCannotBeUsedFromClient() {
        var error = assertThrows(ResponseStatusException.class, () -> ENGINE.apply(base(), PACKAGES, COUPONS,
                null, List.of("OTHER"), "NEW100", LocalDateTime.of(2026, 6, 1, 9, 0)));
        assertEquals("COUPON_NOT_ELIGIBLE", error.getReason());
    }

    @Test
    void expiredCouponIsRejected() {
        var expired = List.of(new CouponRule(3, "OLD", "过期券", "AMOUNT", new BigDecimal("50.00"),
                BigDecimal.ZERO, null, 30, true, null, LocalDateTime.of(2026, 5, 1, 0, 0)));
        var error = assertThrows(ResponseStatusException.class, () -> ENGINE.apply(base(), PACKAGES, expired,
                null, List.of("OLD"), "OLD", LocalDateTime.of(2026, 6, 1, 9, 0)));
        assertEquals("COUPON_EXPIRED", error.getReason());
    }

    @Test
    void pointsDiscountUsesWholeTenThousandBlocks() {
        Quote base = base();
        Quote discounted = PromotionPricing.applyPoints(base, 25_999);
        assertEquals(20_000, discounted.usedPoints());
        assertEquals("20.00", discounted.pointsDiscount());
        assertEquals("-20.00", item(discounted, "POINTS_DISCOUNT"));
        assertEquals("1998.00", discounted.payable());
        assertEquals(discounted.payable(), discounted.items().stream().map(i -> new BigDecimal(i.amount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add).toPlainString());
        assertNotEquals(base.quoteFingerprint(), discounted.quoteFingerprint());
        var insufficient = assertThrows(ResponseStatusException.class,
                () -> PromotionPricing.applyPoints(base, 9_999));
        assertEquals("POINTS_NOT_ENOUGH", insufficient.getReason());
    }

    @Test
    void retainedPointsDiscountDoesNotStackTwiceOnChange() {
        Quote original = PromotionPricing.applyPoints(base(), 10_000);
        Quote changed = ENGINE.apply(base(), PACKAGES, COUPONS, "WEEK", List.of(), null,
                LocalDateTime.of(2026, 6, 1, 9, 0));
        Quote retained = PromotionPricing.retainPoints(original, changed);
        assertEquals(10_000, retained.usedPoints());
        assertEquals("10.00", retained.pointsDiscount());
        assertEquals(new BigDecimal(changed.payable()).subtract(new BigDecimal("10.00")), new BigDecimal(retained.payable()));
        assertEquals(changed.items().size() + 1, retained.items().size());
        assertEquals("2008.00", original.payable(), "原积分报价不被修改");
        assertEquals("1978.04", changed.payable(), "改单基础报价不被修改");
    }
}
