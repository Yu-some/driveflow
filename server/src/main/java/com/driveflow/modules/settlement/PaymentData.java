package com.driveflow.modules.settlement;

import com.driveflow.common.IdempotencyService;

import java.time.Instant;
import java.util.List;

/** 模拟收银台的数据结构：账单汇总、押金明细、流水与付款入参。金额一律以两位小数字符串对外。 */
public final class PaymentData {
    private PaymentData() {
    }

    /** 单笔资金流水。businessKey 固定为「订单 + 阶段 + 押金类型」，同一业务动作重试复用同一条记录。 */
    public record Entry(long id, String businessKey, String kind, String amount, String status,
                        Long sourceEntryId, String billNo, String failureReason,
                        String createdAt, String succeededAt, String channel) {}

    /** 押金明细：VEHICLE 车辆押金、TRAFFIC 违章押金；状态 FROZEN/WAIVED/RELEASED/PARTIALLY_DEDUCTED/DEDUCTED/RELEASE_FAILED。 */
    public record Deposit(String type, String amount, String status) {}

    /** 收银台视图：最终应付、净已付、待补或待退、押金状态与金额、押金明细与全部流水。 */
    public record Ledger(String orderId, String orderNo, String status, int orderVersion, String billNo,
                         String payable, String netPaid, String due, String refundable,
                         String depositStatus, String depositAmount, List<Deposit> deposits,
                         List<Entry> entries, Instant asOf) implements IdempotencyService.Resource {
        @Override public String resourceId() { return orderId; }
    }

    /** 付款入参：INITIAL 首付租金与押金，BALANCE 归还后补款，CASE 租后赔偿补款（需 caseId 与二维码会话）。 */
    public record Pay(String kind, Boolean simulateFailure, String billNo, Integer orderVersion,
                      String channel, Long paymentSessionId, Long caseId) {
        public Pay(String kind, Boolean simulateFailure) { this(kind, simulateFailure, null, null, null, null, null); }
        public Pay(String kind, Boolean simulateFailure, String billNo) {
            this(kind, simulateFailure, billNo, null, null, null, null);
        }
        public Pay(String kind, Boolean simulateFailure, String billNo, Integer orderVersion) {
            this(kind, simulateFailure, billNo, orderVersion, null, null, null);
        }
        public Pay(String kind, Boolean simulateFailure, String billNo, Integer orderVersion,
                   String channel, Long paymentSessionId) {
            this(kind, simulateFailure, billNo, orderVersion, channel, paymentSessionId, null);
        }
    }

    /** 创建（或刷新）一笔模拟付款二维码的入参；CASE 需同时给出 caseId。 */
    public record SessionInput(String kind, String channel, Integer orderVersion, String billNo, Long caseId) {
        public SessionInput(String kind, String channel, Integer orderVersion, String billNo) {
            this(kind, channel, orderVersion, billNo, null);
        }
    }

    /** 十分钟有效的模拟付款会话。qrPayload 仅供前端绘制演示二维码，不对接真实支付。 */
    public record PaymentSession(long id, long orderId, String kind, String channel, String amount,
                                 String status, String qrToken, String qrPayload, Integer orderVersion,
                                 String billNo, Instant createdAt, Instant expiresAt, long remainingSeconds) {}
}
