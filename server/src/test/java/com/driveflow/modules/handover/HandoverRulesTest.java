package com.driveflow.modules.handover;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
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

    @Test
    void timedOverdueAppliesGraceThenStartedHoursAndDailyCap() {
        var agreed = Instant.parse("2026-06-05T04:00:00Z"); // 周五 12:00 约定归还
        var price = new BigDecimal("300.00");
        var hour = new BigDecimal("20.00");
        assertEquals(new BigDecimal("0.00"), HandoverService.timedOverdueFee(agreed, agreed.plusSeconds(30 * 60), price, hour, 30));
        assertEquals(new BigDecimal("20.00"), HandoverService.timedOverdueFee(agreed, agreed.plusSeconds(31 * 60), price, hour, 30));
        // 业务规则 T19 样例：超时 31 分钟，扣宽限后剩 1 分钟 → 1 个开始小时 20 元。
        assertEquals(new BigDecimal("20.00"), HandoverService.timedOverdueFee(agreed, agreed.plusSeconds(61 * 60), price, hour, 30));
        // 超时 24 小时：24 × 20 = 480，封顶一份成交基础日租 300。
        assertEquals(new BigDecimal("300.00"), HandoverService.timedOverdueFee(agreed, agreed.plusSeconds(24 * 3600), price, hour, 30));
        // 超时 25 小时：每开始 24 小时最多一份成交日租，25 个开始小时 500 未超过两份日租 600。
        assertEquals(new BigDecimal("500.00"), HandoverService.timedOverdueFee(agreed, agreed.plusSeconds(25 * 3600), price, hour, 30));
        // 提前还车不产生补收。
        assertEquals(new BigDecimal("0.00"), HandoverService.timedOverdueFee(agreed, agreed.minusSeconds(3600), price, hour, 30));
    }
}
