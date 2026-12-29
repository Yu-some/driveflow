# A 剩余任务验收：改单、续租、换车与交车条件（A2–A5 + A1 前端）

对应分工 A1 前端、A2、A3、A4、A5。依据[业务规则](../02-需求规格说明书/业务规则.md#下一版租车规则)T16–T19、[接口清单](../03-设计规格说明书/接口/接口清单.md#下一版接口草案)与[订单事务与并发回归约定](../03-设计规格说明书/订单事务与并发回归约定.md#下一版事务约束)。

## 一、本次交付

### A1 前端
- `BookingView.vue`：新增“自然日租 / 分时预约”切换；分时模式按北京时间半小时档选择取还日期与时刻，提交 `startAt/endAt`（带 `+08:00` 偏移），报价复用 `QuoteDetails` 的分项展示。
- `OrdersView.vue`：订单列表按约定取还时刻展示时分订单。
- `OrderDetail.vue`：展示约定取还时刻、分时租赁类型、保障/尾段/整备等费用分项；时间轴补充改单、续租、换车事件。
- `api/order.ts`：`Dates` 支持时刻对；`Quote` 增加 `items/payable/deposit` 等字段；补充新错误码提示。

### A2 下单、审批与交车条件
- 时分订单交车前（`OrderService.fulfill` 转入 `RENTING`）校验：
  - 驾驶资格：调用 C 的 `DriverLicenseService.eligibility(userId, 约定归还北京日期, "C1")`，不通过返回 `409 LICENSE_REQUIRED`。
  - 首次付款与车辆押金：通过 `OrderPaymentPort` 查询 D 的 `payment_entry`，需存在成功 `PAY` 与 `VEHICLE` 押金的 `FREEZE/WAIVE`，否则 `409 PAYMENT_REQUIRED`。
- 未支付/未取车到期释放：沿用 `min(约定取车 + 2h, 约定归还)` 过期，`OrderExpiry` 扫描待审与已批准时分单。
- 取消/过期退款：`OrderService.change` 在进入 `CANCELLED/EXPIRED` 时调用 `OrderPaymentPort.refundOnClosed`，按 `orderId:REFUND`、`orderId:RELEASE:类型` 业务键登记退款与解押，并取消该单待处理的变更申请。
- **旧自然日订单保持首版流程不变**（不强制新押金/资格校验），确保历史验收与 D 的旧单结算测试不受影响。
- `OrderPaymentPort` 是订单侧与 D 收银台的适配层：`payment_entry` 表不存在（D 的迁移尚未合入）时付款/押金校验与补退流水自动跳过；D 的收银台合入后即生效，业务键与 D 的 `PaymentService` 一致。

### A3 取车前改单
- 迁移 `V9__order_changes.sql` 新增 `order_change` 表：`kind`（MODIFY/EXTEND/SWAP）、申请时版本、目标时刻/门店/车辆、被释放预约、原/新报价快照、指纹、差额、审核人；`active_order` 生成列唯一约束保证每单最多一笔待处理。
- 接口（`/api/v1`）：
  - `POST /orders/{id}/change-quotes`：本人改单试算，返回原报价、新报价、差价、受影响还车预约。
  - `POST /orders/{id}/changes`：提交改单/续租申请（`Idempotency-Key`，带 `orderVersion`、`quoteFingerprint`、`releaseConfirm`）。
  - `POST /admin/orders/{id}/changes/{changeId}/decision`：取车店或总部审核，`APPROVE/REJECT` + 原因。
  - `GET /orders/{id}/changes`（及 `/admin/orders/{id}/changes`）：查看历次申请与结果。
- 规则：本人已批准、尚未取车且未到原取车时刻；只可改取还时刻与还车店，保留车辆与取车店；提交不预占新增时段；审核时锁车重查版本、时限、库存（排除本单）、路线与报价指纹，价格已变返回 `409 PRICE_CHANGED`，目标被抢返回 `409 VEHICLE_UNAVAILABLE`；失败/拒绝保留有效原单；生效后 `order_version` 递增并更新占用、报价快照与账单；还车店变更时受影响还车预约须确认释放。
- 审核时原取车时刻与新取车时刻均须在未来（由 `proposal` 校验）。

### A4 在租续租
- 本人 `RENTING` 且未到约定归还时刻、新截止晚于原截止、总时长不超过 90 天、新归还时刻在门店营业时间内。
- 只对新增时段报价：沿用原订单的计价版本与保障方案，`BookingPricing.routeRenewal` 不重复收整备费与异地费；累计快照追加新时段分项并重新计算指纹。
- 续租影响已有还车预约时，试算列出将释放的预约，提交必须带 `releaseConfirm=true`；生效时关闭并释放这些预约为 `CANCELLED`，通知本人按新行程重新预约；保留已确认的还车店与异地费。
- 成功后才延长占用并记录 `EXTEND_SUBMIT/EXTEND` 事件与通知；失败、拒绝或目标过期不改原时段与原金额。

### 保障、套餐与行程变更补齐

- 预订页默认沿用选车估价中的基础保障，也可选优享保障或不购买。周租和月租按完整日数判断，选定保障、套餐与优惠券后刷新报价，成交保存方案与优惠明细。
- 审批任务可按改单、续租及待办或历史筛选。总部查看全部门店的记录，门店查看本店作为取车店的记录。报价签发后 15 分钟内须完成申请和审核，超时进入历史，用户可重新试算并提交。
- MySQL 8.4 集成测试验证保障、套餐与优惠券同单成交、套餐变价拒单后券仍可用、套餐停用后按成交条件试算、过期提交和审批、门店任务权限及按类型筛选。前端验证覆盖 lint、类型检查、生产构建及 Chrome 下单和改单审批。

### A5 故障换车与履约
- 门店/总部 `POST /admin/orders/{id}/changes`（`SwapInput`）提议替代车辆；本人 `POST /orders/{id}/changes/{changeId}/confirm` 确认。
- 替代车辆要求：同店上架可租、日租价不低于原车（同级或升级）、目标时段/剩余租期无冲突；确认时锁单重查版本与报价指纹。
- 生效后订单切换车辆与车辆快照、更新报价与账单差额、`order_version` 递增；原车经 `VehicleLifecycle.enterMaintenance` 转维保并记录状态历史；事件 `SWAP_PROPOSE/SWAP` 与通知留痕。
- 确认/提议失败保留原车与原单；无可用车时可由门店或用户按原流程取消订单（或人工处理）。
- 说明：D 的换车交接凭证记录尚未接入（D 的分工项“换车交接”），本次完成订单侧占用、车辆与状态切换。

### 前端变更面板
- 新增 `OrderChangePanel.vue`，挂载在订单详情：
  - 用户：已批准时分单可改单试算/提交；在租可续租试算/提交；受影响预约勾选确认；待处理换车可确认。
  - 管理员：待处理改单/续租可通过/拒绝并填写原因；已批准/在租时分单可输入替代车辆编号与原因提议换车。
  - 展示历次变更记录与状态。

## 二、验证记录

隔离 MySQL 8.4（端口 33188，库 `driveflow_test`）：

```powershell
$env:RUN_MYSQL_TESTS='true'
.\mvnw.cmd -o -B -ntp "-Djacoco.skip=true" "-DforkCount=0" test
```

结果：**111 项通过，0 失败，0 错误，0 跳过**（上一轮 106 项 + 新增 `OrderChangeIntegrationTest` 5 项）：

- 改单试算与生效：新时刻/门店落库、版本递增、同单第二笔待处理申请 `CHANGE_PENDING`。
- 目标时段被他人抢先：提交成功（不预占），审批时 `VEHICLE_UNAVAILABLE`，拒绝后原单与原占用不变。
- 续租：仅新增 2.5 小时计 60.00、整备费不重复；未确认释放预约 `RELEASE_CONFIRM_REQUIRED`；通过后释放预约并通知、总额 180.00。
- 换车：管理员提议、他人确认返回 404、本人确认后车辆切换且原车转 `MAINTENANCE`。
- 交车条件：时分单无有效驾驶资格时 `409 LICENSE_REQUIRED`，订单保持 `APPROVED`。

前端在 `web` 目录执行 `npm run typecheck` 与 `npm run lint` 均通过。

## 三、协作提醒

- **D**：A 的迁移已占 `V9__order_changes.sql`，D 的 `payment_entry` 迁移在 rebase 到最新 `main` 后请改为 `V10__simulated_payments.sql`；`OrderPaymentPort` 期望 `payment_entry` 具备 D 分支中的表结构（`business_key/kind/amount/status/deposit_type/source_entry_id/bill_no/operator_id/succeeded_at`），并在 `payment_entry` 存在时自动启用付款/押金交车条件、取消退款与变更差额流水。D 的 `PaymentService` 与 `OrderPaymentPort` 业务键相同，合入时请优先让 `OrderService` 调用 `OrderPaymentPort` 或由其委托 `PaymentService`，避免双重记账。
- **B**：`BookingPricing.routeAt/routeRenewal`（时分与续租分段试算）与 `calculateTimed` 请评审；`Quote.deposit` 仍为空待 B/D 对齐。
- **C**：改单/续租/换车事件与通知使用 `OrderNotifications.write`，通知文案可在 C2 通知中心统一格式化；`TripController` 已使用 `endAt`。
- **未完成项**：D 的换车交接记录与归还后超时补收（D2）仍由 D 实现；前端 C 的行程页续租入口可复用 `OrderChangePanel` 的续租交互。
