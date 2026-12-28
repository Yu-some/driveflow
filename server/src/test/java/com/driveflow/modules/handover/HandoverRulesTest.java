package com.driveflow.modules.handover;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HandoverRulesTest {

    @Test
    void overdueDaysCountNaturalDays() {
        var agreedEnd = LocalDate.parse("2027-01-11");
        assertEquals(0, HandoverService.overdueDays(agreedEnd, LocalDate.parse("2027-01-11")));
        assertEquals(0, HandoverService.overdueDays(agreedEnd, LocalDate.parse("2027-01-10")));
        assertEquals(2, HandoverService.overdueDays(agreedEnd, LocalDate.parse("2027-01-13")));
        // 跨月按自然日计算，不能用 Period.getDays()。
        assertEquals(28, HandoverService.overdueDays(LocalDate.parse("2027-01-31"), LocalDate.parse("2027-02-28")));
    }

    @Test
    void overdueFeeUsesSnapshotBasePriceWithoutDiscount() {
        assertEquals(new BigDecimal("600.00"), HandoverService.overdueFee(new BigDecimal("300"), 2));
        assertEquals(new BigDecimal("0.00"), HandoverService.overdueFee(new BigDecimal("300"), 0));
    }
}
