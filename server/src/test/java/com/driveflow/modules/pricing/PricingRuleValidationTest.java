package com.driveflow.modules.pricing;

import com.driveflow.modules.pricing.BookingPricing.Tier;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PricingRuleValidationTest {
    private static void rejected(BigDecimal weekend, List<Tier> tiers) {
        var blocked = assertThrows(ResponseStatusException.class,
                () -> PricingRules.validated(new PricingRules.Input(weekend, tiers)));
        assertEquals(400, blocked.getStatusCode().value());
        assertEquals("INVALID_RULE", blocked.getReason());
    }

    private static Tier tier(int days, String rate) {
        return new Tier(days, new BigDecimal(rate));
    }

    @Test
    void keepsHitTierOnlyAndOrdersByMinimumDays() {
        var tiers = PricingRules.validated(new PricingRules.Input(new BigDecimal("1.20"),
                List.of(tier(30, "0.80"), tier(3, "0.95"), tier(7, "0.90"))));
        assertEquals(List.of(3, 7, 30), List.of(tiers[0].minDays(), tiers[1].minDays(), tiers[2].minDays()));
    }

    @Test
    void acceptsNoTierAtAll() {
        assertEquals(0, PricingRules.validated(new PricingRules.Input(new BigDecimal("1"), List.of())).length);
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
}
