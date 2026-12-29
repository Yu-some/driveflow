# 结算超付自动退款与模拟失败（D 退款结算补齐）

## 补齐内容
- **超付自动退款**：`SettlementService.settle` 在最终应付低于净已付（差额为负）时调用 `PaymentService.refundOverpaid`，按唯一业务键 `orderId:OVERPAID_REFUND` 登记原路模拟退款（REFUND 流水，来源为最近一笔成功付款/补款）。同一订单重试或重复结算不会重复退款；退款失败不阻塞结算单与押金解押，保留 FAILED 流水供原流水重试。
- **模拟失败操作**：`POST /admin/orders/{id}/settle` 支持可选请求体 `{ simulateRefundFailure, simulateReleaseFailure }`；`refundOverpaid`、`refundOnClosed`、`releaseOnSettled`/`releaseDeposit` 均支持模拟失败参数，失败时写入带 `failure_reason` 的 FAILED 流水（“模拟退款失败”“模拟解押失败”），不置为成功。
- **重试**：沿用现有 `POST /admin/orders/{id}/ledger/{entryId}/retry`，按原流水更新为 SUCCESS，不新增流水。
- **前端**：`api/settlement.ts` 的 `settle` 支持传入两个模拟选项；订单详情“确认结算”对话框增加“演练：模拟退款失败/模拟押金解押失败”勾选；`PaymentDesk` 已展示 FAILED 流水与重试按钮（退款/解押）。
- 错误提示补充 `BALANCE_UNPAID`、`AFTER_RENTAL_PENDING`。

## 验证
- 新增 `TimedSettlementIntegrationTest.overpaidSettlementRefundsAutomaticallyAndSimulatedFailuresCanBeRetried`：应付 100、净已付 120 → 结算自动登记 20 元退款；模拟退款/解押失败留下 1 条 FAILED REFUND + 2 条 FAILED RELEASE；重试后净已付 100、待退 0、押金 RELEASED；重复结算不重复退款。
- 隔离 MySQL 8.4 全量后端：**153 项通过，0 失败、0 跳过**。
- 前端 `npm run typecheck`、`npm run lint` 通过。
## 第二轮补齐（V19 账单冻结）
- 迁移 V19__bill_freeze.sql：ental_order.bill_no（唯一，BILL-订单号）、inal_bill_snapshot（应收/净已付/待补/待退/分项/冻结时刻）、ill_frozen_at；验收归还时由 OrderService.fulfill(RETURNED) 冻结一次。
- payment_entry.bill_no 与收银台 Ledger.billNo 关联冻结账单；超付退款业务键改为 orderId:BILL:{billNo}:REFUND；BALANCE 补款传入的 illNo 不匹配返回 BILL_CHANGED；前端收银台自动回传账单号。
- 取消接口支持 simulateRefundFailure（order 侧 + 收银台端口均支持模拟失败写 FAILED 退款/解押流水），订单详情取消对话框提供演练勾选。
- 新增 HTTP 层测试（MockMvc：结算选项请求体、账单号落库、普通用户调用结算/重试 403、管理员重试成功、ledger 返回 billNo 与待退 0）与并发测试（4 线程同时结算仅 1 次成功、结算单 1 份、超付退款 1 笔）；新增取消退款模拟失败后可重试测试。
- 业务规则 T18、接口规范、接口清单、数据字典同步补充；全量后端 **155 项通过，0 失败、0 跳过**；前端 typecheck/lint 通过。
