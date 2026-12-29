package com.driveflow.modules.settlement;

import java.time.Instant;
import java.util.List;

/** 模拟收银台的数据结构：账单汇总、流水与付款入参。金额一律以两位小数字符串对外。 */
public final class PaymentData {
    private PaymentData() {
    }

    /** 单笔资金流水。businessKey 固定为「订单 + 阶段」，同一业务动作重试复用同一条记录。 */
    public record Entry(long id, String businessKey, String kind, String amount, String status,
                        Long sourceEntryId, String billNo, String failureReason,
                        String createdAt, String succeededAt) {}

    /** 收银台视图：最终应付、净已付、待补或待退、押金状态与全部流水。 */
    public record Ledger(String orderId, String orderNo, String status, String billNo,
                         String payable, String netPaid, String due, String refundable,
                         String depositStatus, String depositAmount, List<Entry> entries, Instant asOf) {}

    /** 付款入参：INITIAL 首付租金与押金，BALANCE 归还后补款；simulateFailure 用于演练失败分支。 */
    public record Pay(String kind, Boolean simulateFailure) {}
}