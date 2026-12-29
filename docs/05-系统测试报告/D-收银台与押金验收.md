# D · 收银台、押金与退款验收（T18 / D1）

对应任务：`租车功能升级与四人分工.md` 第一轮 **D1 模拟收银台、押金和退款**。
对应规则：`业务规则.md#下一版租车规则` T18；数据来源：`数据字典.md#下一版数据草案` 的资金流水草案。
实现分支：`feat/d-cashier-payments`（PR #43）。

## 一、账务口径（租金与押金分开记账）

| 概念 | 计算方式 | 说明 |
| --- | --- | --- |
| 最终应付 `payable` | 成交租金 + 异地费 + 冻结补收（逾期等） | 不含押金 |
| 净已付 `netPaid` | 成功付款 + 成功补款 − 成功退款 | 不含押金 |
| 待补 `due` | max(0, 应付 − 净已付) | 正数补收 |
| 待退 `refundable` | max(0, 净已付 − 应付) | 负数退还 |
| 押金 | 车辆押金、违章押金分开成行 | 冻结、免押、解冻都不进营收 |
| 营收 | 只认 `settlement.paid_amount` 一次 | 重复结算不增加收入 |

## 二、四份交接样例

样例一 **已付**（审批通过、收银台首付成功）：

```json
{"orderId":"12","status":"APPROVED","payable":"1255.00","netPaid":"1255.00","due":"0.00",
 "refundable":"0.00","depositStatus":"FROZEN","depositAmount":"2000.00",
 "deposits":[{"type":"VEHICLE","amount":"2000.00","status":"FROZEN"}],
 "entries":[{"kind":"PAY","amount":"1255.00","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"2000.00","status":"SUCCESS"}]}
```

样例二 **未付**（审批通过、还没付款）：

```json
{"status":"APPROVED","payable":"1255.00","netPaid":"0.00","due":"1255.00",
 "depositStatus":"NONE","depositAmount":"0.00","deposits":[],"entries":[]}
```

样例三 **押金冻结与免押**：

```json
{"depositStatus":"FROZEN","depositAmount":"2000.00",
 "deposits":[{"type":"VEHICLE","amount":"2000.00","status":"FROZEN"}]}
```

```json
{"depositStatus":"WAIVED","depositAmount":"0.00",
 "deposits":[{"type":"VEHICLE","amount":"2000.00","status":"WAIVED"}],
 "entries":[{"kind":"PAY","amount":"1255.00","status":"SUCCESS"},
            {"kind":"WAIVE","amount":"2000.00","status":"SUCCESS"}]}
```

免押依据 C 的模拟免押资格（`DriverLicenseService.eligibility(...).depositFreeEligible()`）；
免押单没有冻结，因此取消时不产生解冻流水。违章押金类型 `TRAFFIC` 已预留，费率为 0 时不下单。

样例四 **退款**（交车前取消或过期，按净已付退款并解冻）：

```json
{"status":"CANCELLED","netPaid":"0.00","depositStatus":"RELEASED","depositAmount":"0.00",
 "entries":[{"kind":"PAY","amount":"1255.00","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"2000.00","status":"SUCCESS"},
            {"kind":"REFUND","amount":"1255.00","status":"SUCCESS","sourceEntryId":1},
            {"kind":"RELEASE","amount":"2000.00","status":"SUCCESS","sourceEntryId":2}]}
```

退款失败时该行 `status=FAILED` 并带 `failureReason`，总部或经办门店走
`POST /admin/orders/{id}/ledger/{entryId}/retry` 复用原流水重试，成功不新增记录。

## 三、整组资金对账复算

样例：预付 900 元、续租补 200 元、归还油费 30 元，另冻押金 1000 元。

| 项目 | 金额 | 计入营收 |
| --- | --- | --- |
| 预付租金 | 900.00 | 是 |
| 续租补款 | 200.00 | 是 |
| 归还油费补款 | 30.00 | 是 |
| 净已付合计 | 1130.00 | 应付 1130.00，差额 0 |
| 车辆押金冻结 | 1000.00 | 否，单列 |
| 最终收入 | 1130.00 | 只记一张结算单 |

重复结算时差额为 0，`settlement` 仍只有一条，收入不增加。该口径由
`SettlementRulesTest#cashierSeparatesDepositFromRentAndReconcilesTheGroupSample` 以 900/200/30/1000 复算，
`DModuleIntegrationTest#settlementCountsRentOnlyAndKeepsTheDepositOutOfRevenue` 用真实订单核对结算单与押金状态。

## 四、接口（供 A 收进 `接口清单.md` 与 `openapi.json`）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v1/orders/{id}/payments` | 本人首付 `INITIAL` 或补款 `BALANCE`，可带 `simulateFailure` 演练失败 |
| GET | `/api/v1/orders/{id}/ledger` | 本人、有权履约的门店或总部查账 |
| GET | `/api/v1/admin/orders/{id}/ledger` | 管理端查账（同上，走后台前缀） |
| POST | `/api/v1/admin/orders/{id}/ledger/{entryId}/retry` | 只重试失败或待处理的退款、解冻流水 |

## 五、表结构（供 A 收进 `数据字典.md`）

`payment_entry`：资金流水，迁移 `V7__simulated_payments.sql`。

| 中文名 | 字段 | 类型 | 空值 | 约束与备注 |
| --- | --- | --- | --- | --- |
| 订单 | order_id | BIGINT | 必填 | FK rental_order.id |
| 业务键 | business_key | VARCHAR(96) | 必填 | 唯一，同一动作重试复用一条 |
| 类型 | kind | VARCHAR(16) | 必填 | PAY/SUPPLEMENT/REFUND/FREEZE/WAIVE/RELEASE |
| 金额 | amount | DECIMAL(12,2) | 必填 | 恒为正 |
| 状态 | status | VARCHAR(12) | 必填 | SUCCESS/FAILED |
| 押金类型 | deposit_type | VARCHAR(16) | 可空 | VEHICLE/TRAFFIC，租金类流水为空 |
| 原流水 | source_entry_id | BIGINT | 可空 | FK payment_entry.id，退款与解冻引用 |
| 账单号 | bill_no | VARCHAR(40) | 可空 | 账单冻结随 D2 落地后写入 |
| 失败摘要 | failure_reason | VARCHAR(200) | 可空 | 失败原因 |
| 经办人 | operator_id | BIGINT | 必填 | FK user_account.id |
| 成功时刻 | succeeded_at | DATETIME(3) | 可空 | 失败为空 |

U(business_key)　I(order_id,id)　I(kind,status)

## 六、本机实测

- 全量 `mvn test`（真实 MySQL + MockMvc）：**96 项 0 失败**，其中 `DModuleIntegrationTest` 31 项、`SettlementRulesTest` 3 项
- 关键用例：重复提交只留 2 条成功流水；模拟失败净已付 0.00、押金 NONE；逾期一天差额 300.00 未补款返回 `409 BALANCE_UNPAID`；免押单押金 `WAIVED` 且取消不产生解冻；结算后押金 `RELEASED`、营收等于应付且不含押金；退款失败按原流水重试成功
- `PaymentService` 指令覆盖 92.5%（975/1054）、分支覆盖 77.9%（60/77），见 JaCoCo 报告

## 七、待确认

1. 违章押金费率：`TRAFFIC_DEPOSIT` 现为 0，等 A 在交接前确认数值
2. 交车前取消、过期的退款调用点：需 A 在 `OrderService.cancel/expire` 调用 `PaymentService.refundOnClosed(orderId, operatorId)`
3. 演示车辆押金 2000 元取自 T18 联算样例；B 的 `feat/b-vehicle-pricing` 合并后改为读报价 `deposit`
4. 账单号与账单冻结（`final_bill_snapshot`）随 D2 与费用分项一起做