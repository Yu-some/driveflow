# D · 收银台、押金与退款验收（T18 / D1）

对应任务：`租车功能升级与四人分工.md` 第一轮 **D1 模拟收银台、押金和退款**。
对应规则：`业务规则.md#下一版租车规则` T18；数据来源：`数据字典.md#下一版数据草案` 的资金流水草案。
实现来源：原分支 `feat/d-cashier-payments`（PR #43，已被 main 上的同类实现取代并关闭），迁移以 `V10__simulated_payments.sql` 合入 main；押金按 A 确认的 T18/T19 口径修正（见 `D-收银台押金与时分结算完成记录.md`），账单冻结由 `V19__bill_freeze.sql` 补齐。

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
 "refundable":"0.00","depositStatus":"FROZEN","depositAmount":"2500.00",
 "deposits":[{"type":"VEHICLE","amount":"2000.00","status":"FROZEN"},
             {"type":"TRAFFIC","amount":"500.00","status":"FROZEN"}],
 "entries":[{"kind":"PAY","amount":"1255.00","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"2000.00","depositType":"VEHICLE","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"500.00","depositType":"TRAFFIC","status":"SUCCESS"}]}
```

样例二 **未付**（审批通过、还没付款）：

```json
{"status":"APPROVED","payable":"1255.00","netPaid":"0.00","due":"1255.00",
 "depositStatus":"NONE","depositAmount":"0.00","deposits":[],"entries":[]}
```

样例三 **押金冻结与免押**（车辆押金 2,000 元可免押，违章押金 500 元始终冻结）：

```json
{"depositStatus":"FROZEN","depositAmount":"2500.00",
 "deposits":[{"type":"VEHICLE","amount":"2000.00","status":"FROZEN"},
             {"type":"TRAFFIC","amount":"500.00","status":"FROZEN"}]}
```

```json
{"depositStatus":"FROZEN","depositAmount":"500.00",
 "deposits":[{"type":"VEHICLE","amount":"2000.00","status":"WAIVED"},
             {"type":"TRAFFIC","amount":"500.00","status":"FROZEN"}],
 "entries":[{"kind":"PAY","amount":"1255.00","status":"SUCCESS"},
            {"kind":"WAIVE","amount":"2000.00","depositType":"VEHICLE","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"500.00","depositType":"TRAFFIC","status":"SUCCESS"}]}
```

免押依据 C 的模拟免押资格（`DriverLicenseService.eligibility(...).depositFreeEligible()`）；
免押只作用于车辆押金，违章押金对所有订单照冻，因此免押单取消时仍有一条违章押金解冻流水。

样例四 **退款**（交车前取消或过期，按净已付退款并解冻；非免押单冻结车辆 2,000 与违章 500，故解冻两条）：

```json
{"status":"CANCELLED","netPaid":"0.00","depositStatus":"RELEASED","depositAmount":"0.00",
 "entries":[{"kind":"PAY","amount":"1255.00","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"2000.00","depositType":"VEHICLE","status":"SUCCESS"},
            {"kind":"FREEZE","amount":"500.00","depositType":"TRAFFIC","status":"SUCCESS"},
            {"kind":"REFUND","amount":"1255.00","status":"SUCCESS","sourceEntryId":1},
            {"kind":"RELEASE","amount":"2000.00","depositType":"VEHICLE","status":"SUCCESS","sourceEntryId":2},
            {"kind":"RELEASE","amount":"500.00","depositType":"TRAFFIC","status":"SUCCESS","sourceEntryId":3}]}
```

退款失败时该行 `status=FAILED` 并带 `failureReason`，总部或经办门店走
`POST /admin/orders/{id}/ledger/{entryId}/retry` 复用原流水重试，成功不新增记录。

## 三、整组资金对账复算

样例：预付 900 元、续租补 200 元、归还油费 30 元，另冻一笔示例押金 1000 元（该 1000 元是规则复算用的抽象数值，真实押金按车辆 2,000 与违章 500 分类型冻结）。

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

`payment_entry`：资金流水，迁移 `V10__simulated_payments.sql`。

| 中文名 | 字段 | 类型 | 空值 | 约束与备注 |
| --- | --- | --- | --- | --- |
| 订单 | order_id | BIGINT | 必填 | FK rental_order.id |
| 业务键 | business_key | VARCHAR(96) | 必填 | 唯一，同一动作重试复用一条；账单冻结后超付退款用 `orderId:BILL:{bill_no}:REFUND`，未冻结时用 `orderId:OVERPAID_REFUND` |
| 类型 | kind | VARCHAR(16) | 必填 | PAY/SUPPLEMENT/REFUND/FREEZE/WAIVE/RELEASE/DEDUCT |
| 金额 | amount | DECIMAL(12,2) | 必填 | 恒为正 |
| 状态 | status | VARCHAR(12) | 必填 | SUCCESS/FAILED |
| 押金类型 | deposit_type | VARCHAR(16) | 可空 | VEHICLE/TRAFFIC，租金类流水为空 |
| 原流水 | source_entry_id | BIGINT | 可空 | FK payment_entry.id，退款与解冻引用 |
| 账单号 | bill_no | VARCHAR(40) | 可空 | 取自 `rental_order.bill_no`（验收归还时由 `V19__bill_freeze.sql` 冻结），未冻结时为空；账单凭证按需导出 PDF |
| 失败摘要 | failure_reason | VARCHAR(200) | 可空 | 失败原因 |
| 经办人 | operator_id | BIGINT | 必填 | FK user_account.id |
| 成功时刻 | succeeded_at | DATETIME(3) | 可空 | 失败为空 |

U(business_key)　I(order_id,id)　I(kind,status)

## 六、本机实测（main 最新基线，2026-12-29）

- 空库 `driveflow_test` 由 Flyway 从 V1 依次执行 19 个迁移到 **v26**，`V10__simulated_payments.sql`、`V11__d_remaining.sql`、`V15__d_completion.sql`、`V19__bill_freeze.sql` 无冲突
- 全量 `mvn -o test jacoco:report`（真实 MySQL + MockMvc）：**157 项 0 失败 0 错误 0 跳过**，其中 `DModuleIntegrationTest` 31 项、`TimedSettlementIntegrationTest` 9 项、`D3D4D5IntegrationTest` 3 项、`SettlementRulesTest` 3 项
- 关键用例：非免押首付产生 `PAY` + `FREEZE VEHICLE 2000` + `FREEZE TRAFFIC 500` 三条成功流水，押金合计 2,500；免押单 `WAIVED` 车辆押金 + 冻结违章押金，`depositAmount=500.00`；模拟失败净已付 0.00、押金 `NONE`；差额未补返回 `409 BALANCE_UNPAID`；结算后押金 `RELEASED`、营收等于应付且不含押金；退款失败按原流水重试成功；验收归还冻结账单号后，补款与超付退款按 `bill_no` 关联，账单号不符返回 `BILL_CHANGED`
- 覆盖率：`PaymentService` 行 94.7%、指令 93.3%、分支 68.9%；`SettlementService` 行 100%、分支 91.7%；`HandoverService` 行 92.5%、分支 71.9%；全库行覆盖 91.0%
- 前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、`vite build` 均通过

## 七、此前待确认项的处置

1. 违章押金费率：A 已确认 **500 元/单、不参与免押**，代码 `TRAFFIC_DEPOSIT=500.00` 常冻
2. 交车前取消、过期的退款调用点：A 已通过 `OrderPaymentPort.refundOnClosed` 接入，业务键与本类一致，不重复记账
3. 车辆押金：A 定为演示 2,000 元；B 的报价 `Quote.deposit` 同时返回应冻合计（未免押 2,500 / 免押 500），两者口径一致
4. 账单：验收归还时由 `V19__bill_freeze.sql` 冻结 `bill_no`、`final_bill_snapshot` 与冻结时刻，补款、超付退款与解押都引用该账单号；账单 PDF 仍按需由结算单与资金流水汇总导出（`GET /orders/{id}/bill.pdf`）