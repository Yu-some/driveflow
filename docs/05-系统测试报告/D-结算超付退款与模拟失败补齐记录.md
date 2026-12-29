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