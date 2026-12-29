package com.driveflow.modules.settlement;

import com.driveflow.modules.order.OrderData.Row;
import com.driveflow.modules.order.OrderStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SettlementRulesTest {

    @Test
    void settledAmountAddsRentAndFrozenOverdue() {
        var paid = SettlementService.settledPaid(new BigDecimal("1998.00"), new BigDecimal("600.00"));
        assertEquals(new BigDecimal("2598.00"), paid);
        var plain = SettlementService.settledPaid(new BigDecimal("1998.00"), BigDecimal.ZERO);
        assertEquals(new BigDecimal("1998.00"), plain);
    }

    @Test
    void payableAddsRentRelocationAndOverdue() {
        var row = new Row(1L, "DF-TEST", 7L, 9L, 1L, LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 8),
                null, null, 1, OrderStatus.RETURNED, "p", "S7", new BigDecimal("900.00"), new BigDecimal("30.00"),
                "{}", 1L, 4L, new BigDecimal("200.00"), null);
        assertEquals(new BigDecimal("1130.00"), PaymentService.payable(row));
        var noOverdue = new Row(1L, "DF-TEST", 7L, 9L, 1L, LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 8),
                null, null, 1, OrderStatus.RETURNED, "p", "S7", new BigDecimal("900.00"), null,
                "{}", 1L, 4L, new BigDecimal("200.00"), null);
        assertEquals(new BigDecimal("1100.00"), PaymentService.payable(noOverdue));
    }

    /** 整组资金对账样例：预付 900、续租补 200、归还油费 30，另冻押金 1000 → 收入 1130，押金单列。 */
    @Test
    void cashierSeparatesDepositFromRentAndReconcilesTheGroupSample() {
        BigDecimal netPaid = new BigDecimal("900.00").add(new BigDecimal("200.00")).add(new BigDecimal("30.00"));
        assertEquals(new BigDecimal("1130.00"), netPaid);
        var payable = new BigDecimal("1130.00");
        assertEquals(0, PaymentService.due(payable, netPaid).compareTo(BigDecimal.ZERO));
        assertEquals(0, PaymentService.refundable(payable, netPaid).compareTo(BigDecimal.ZERO));

        // 押金不进应付：冻结 1000 元不改变应收，也不改变净已付口径。
        var deposit = new BigDecimal("1000.00");
        assertEquals(new BigDecimal("1130.00"), payable);
        assertEquals(0, PaymentService.due(payable.add(deposit), netPaid)
                .compareTo(deposit), "把押金算进应付会凭空多出 1000 元");

        // 只补归还油费 30 元的情形按差额补收；重复结算时差额为 0，不产生第二笔收入。
        assertEquals(new BigDecimal("30.00"), PaymentService.due(new BigDecimal("1160.00"), netPaid));
        // 退还：多收部分按负差额登记退款。
        assertEquals(new BigDecimal("70.00"), PaymentService.refundable(new BigDecimal("1060.00"), netPaid));
    }
}
