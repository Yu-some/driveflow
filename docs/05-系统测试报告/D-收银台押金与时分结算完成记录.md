# D 剩余项完成记录：收银台合入、押金口径与时分超时结算（D1 收尾 + D2 核心）

对应分工 D1（模拟收银台、押金和退款）与 D2（油电、超时与差额结算）。在 D 的 `feat/d-cashier-payments`（PR #43，b14f98b）基础上完成合入与补齐。

## 一、集成 D1 收银台

- 合入 D 分支 3 个提交：`PaymentService/PaymentData/Payments`、`SettlementService` 差额校验与结算后解押、`PaymentDesk.vue`/`api/payment.ts`、`DModuleIntegrationTest`/`SettlementRulesTest` 与验收文档。
- 迁移编号由 `V7__simulated_payments.sql` 改为 **`V10__simulated_payments.sql`**，避开 main 已占用的 V7（B 的车辆属性与保障）、V8（A 的时分字段）、V9（A 的 `order_change`）。
- `OrderDetail.vue` 挂载 `PaymentDesk`（保留 A 的 `OrderChangePanel`），首付、补款、押金明细、资金流水与失败重试入口可用。
- 修复 `PaymentDesk.vue` 两处 `catch (e: any)` 以通过 ESLint。

## 二、按 A 确认的新押金口径修正

业务规则 T18/T19 已确认（A 在交接前定的演示参数）：

| 押金类型 | 金额 | 免押 | 何时冻结/解冻 |
| --- | --- | --- | --- |
| 车辆押金 VEHICLE | 2,000.00 元 | 符合模拟免押资格记 `WAIVE`，不冻结 | 首次付款成功时；取消、过期或结清后解冻 |
| 违章押金 TRAFFIC | 500.00 元 | **不参与免押**，所有订单均冻结 | 首次付款成功时；取消、过期或结清后解冻 |

- `PaymentService.TRAFFIC_DEPOSIT` 由 `0.00` 改为 `500.00`；`freezeDeposit` 不再在免押分支提前返回：免押订单车辆押金记 `WAIVE`、违章押金仍记 `FREEZE 500`。
- 非免押订单首次付款产生 3 条流水：`PAY`（租金）+ `FREEZE VEHICLE 2000` + `FREEZE TRAFFIC 500`；押金合计 2,500 元。
- 同步更新 `DModuleIntegrationTest` 的期望：流水 3 条、押金明细 2 行、免押订单 `depositStatus=FROZEN` 且 `depositAmount=500.00`（仅违章押金冻结），取消时解冻 1 条违章押金。
- `D-收银台与押金验收.md` 中旧的“免押后无任何押金/共 2,000 元流水”示例以本次口径为准。

## 三、A 的订单入口与 D 收银台打通

- `OrderService` 的时分订单交车前条件（`OrderPaymentPort`）现在针对真实 `payment_entry` 生效：未首付或未冻结车辆押金返回 `409 PAYMENT_REQUIRED`；有效驾驶资格校验继续保留。
- 取消/过期由 `OrderService.change` 调用 `OrderPaymentPort.refundOnClosed`，按 `orderId:REFUND`、`orderId:RELEASE:类型` 登记退款与两条解押流水，与 D 的 `PaymentService` 业务键一致，不会重复记账。
- 改单/续租生效差额由 `OrderPaymentPort.recordChangeDelta` 按 `orderId:CHANGE:变更编号` 记 `SUPPLEMENT` 或 `REFUND`；未支付的订单只更新应付额，不产生资金流水。

## 四、D2：时分订单超时补收（T16）

`HandoverService.returnCar` 对时分订单不再使用自然日逾期算法，改为：

- 以服务端收到的有效归还时刻 `clock.instant()` 为实际归还时刻（整备与门店复核等待不计入）。
- 约定归还时刻取自订单 `end_at`；宽限期、超时小时费率取自订单原计价版本（`pricing_version`，按订单 `pricing_id`）。
- 规则：超出约定时刻但在宽限内不收费；超过宽限后按“每开始一小时 × 超时费率”补收；自约定归还时刻起每开始 24 小时，以成交基础日租（报价快照 `dailyPrice`）封顶一份。
- 提前归还可在订单详情申请提前还车退款，按实际租期重算差额并走原结算退款；未申请时沿用原租金且不产生补收；旧自然日订单继续使用原自然日逾期算法。
- 冻结补收写入订单 `overdue_amount`，结算单实收 = 成交租金 + 冻结补收；已有收银台流水的订单必须先补足差额才能确认结算单（`BALANCE_UNPAID`），结清后由 D 的 `PaymentService.releaseOnSettled` 解冻全部押金。

## 五、验证记录

隔离 MySQL 8.4（库 `driveflow_test`，Flyway 自动执行 V10）：

- 新增 `TimedSettlementIntegrationTest` 3 项，全部在真实 `payment_entry` 上运行：
  1. 时分订单未付款交车 → `409 PAYMENT_REQUIRED`；首付 120 元冻结 2,500 元（3 条流水）；出车后模拟晚还 2 小时 → 补收 40 元；归还后 `payable=160`、`netPaid=120`、`due=40`，结算被 `BALANCE_UNPAID` 拒绝；补款后 `netPaid=160`，结算成功且押金 `RELEASED`。
  2. 已付款时分订单取消 → 退款 120 元 + 两条解押流水，净已付 0、押金 `RELEASED`。
  3. 已付款订单改单延长至 17:30 → 差额 60 元自动记 `SUPPLEMENT`，`netPaid=180`、`payable=180`、`due=0`。
- 新增 `HandoverRulesTest.timedOverdueAppliesGraceThenStartedHoursAndDailyCap`：宽限 30 分钟、每开始一小时 20 元、24 小时封顶 300 元、25 小时 500 元、提前归还 0 元。
- 全量后端测试：**123 项通过，0 失败，0 错误，0 跳过**（命令：`mvnw -o -B -ntp "-Djacoco.skip=true" "-DforkCount=0" test`，`RUN_MYSQL_TESTS=true`）。
- 前端：`npm run typecheck`、`npm run lint`、`npm run build` 全部通过。

## 六、仍未包含的 D 项

- D2 的“出还油电读数”字段与表单采集（涉及 `handover` 扩展字段与前端交接表单）尚未加入。
- D3 自助交接与复核、D4 合同与变更补退凭证/追溯、D5 车损违章与租后账务仍未实现，后续可继续按分工补齐。
