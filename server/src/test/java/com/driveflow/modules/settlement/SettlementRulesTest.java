package com.driveflow.modules.settlement;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SettlementRulesTest {

    @Test
    void settledAmountAddsRentAndFrozenOverdue() {
        var paid = SettlementService.settledPaid(new BigDecimal("1998.00"), new BigDecimal("600.00"));
        assertEquals(new BigDecimal("2598.00"), paid);
        var plain = SettlementService.settledPaid(new BigDecimal("1998.00"), BigDecimal.ZERO);
        assertEquals(new BigDecimal("1998.00"), plain);
    }
}
