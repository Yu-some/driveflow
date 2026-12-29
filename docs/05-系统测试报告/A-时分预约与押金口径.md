# A 时分预约字段与押金口径（第一轮 A1 增量）

对应分工 A1（时分预约与库存）与 D 在收银台交接中提出的三项需求。依据[业务规则](../02-需求规格说明书/业务规则.md#下一版租车规则)T16、T17、T18、T19 与[数据字典](../03-设计规格说明书/数据库/数据字典.md#下一版数据草案)。

## 一、对 D 三项需求的答复

| D 的需求 | A 的答复 | 状态 |
| --- | --- | --- |
| 订单时间字段 `start_at`、`end_at` 精确到时分 | 迁移 `V8__rental_order_time_slots.sql` 新增 UTC 时刻列、`order_version`，替换原 1–90 天检查；`OrderData.Row.startAt()/endAt()` 返回 `Instant`，`Order` 接口返回带 `+08:00` 的约定时刻；时分单经 `/quotes`、`/orders` 传 `startAt`/`endAt` 落库 | 本分支已实现，待评审合并 |
| 把 `feat/b-vehicle-pricing` 合进 `main` | 已合入：PR #44（`65f44d5`），含 `protection_plan_version`、`quote.items` 与 `Quote.deposit` 字段 | 已完成。注意 D 分支需 rebase 到含本迁移的最新 `main`，并把 `V7__simulated_payments.sql` 改为 **V9**（V7 已被 B 占用、V8 为本次 A 的迁移） |
| 违章押金费率给一个数 | A 确认演示口径：车辆押金 2,000 元/单；违章押金 **500 元/单**；免押只免车辆押金，违章押金不参与免押；首次付款成功时一并冻结 | 已写入业务规则 T18，D 的 `TRAFFIC_DEPOSIT` 填 `500.00` |

补充提醒（交给 B、D）：`main` 上 `Quote.deposit` 目前仍为 `null`（B 的文档写明“押金金额待 D1 给出规则”）。D 的账单快照若需要“真实押金”，需由 B 在报价中填入或 D 按押金口径读取；这是 B/D 的后续项，不在本分支处理。

## 二、本分支改动（`feat/3-rental-time-slots`，基于 `main 65f44d5`）

- **迁移 V8**：`rental_order` 增加 `start_at`、`end_at`（`DATETIME(3)`，UTC，旧单为空）、`order_version`（默认 1）；删除 `rental_order_chk_2`，新增 `chk_rental_order_term` 分别约束自然日路径（1–90 天）与时分路径（30 分钟至 90 天）；新增 `idx_rental_order_timed`。
- **请求与模型**：`Dates`、`Booking` 支持二选一传入日期对或时刻对（另可传 `protectionPlanId`），旧构造器保留；`Order` 返回 `startAt`、`endAt`、`orderVersion`；`Row` 增加 `startAt`、`endAt`、`orderVersion`，由 `OrderStore` 显式映射。
- **`Availability`**：新增时分校验（北京时间半小时档、30 分钟至 90 天、取车在将来、门店营业区间 `[开门, 闭店)`）；新增 `blockedAt` 处理与既有订单的占用冲突（`[start_at, end_at + 整备分钟)`）、旧自然日单按覆盖日期保守冲突、逾期未还与异地尾单衔接；日级 `periods/calendar` 把时分单折算为覆盖日期，旧日历查询继续可用。
- **`OrderService` / `OrderStore` / `OrderExpiry`**：时分下单复算并落库；待审/已批准的未取车单在 `min(约定取车 + 2 小时, 约定归还)` 过期释放；交车核对约定时刻窗口与上一单整备完成；取消沿用原状态守卫。
- **`BookingPricing`（B 的模块，待 B 评审）**：新增 `routeAt` / `calculateTimed`，按 B 文档与 T16/T19 计算完整日（按各 24 小时段起点的北京星期取价）、长租档、尾段小时费（每开始一小时、封顶该段日价）、保障（每开始 24 小时计一天）、一次性整备费与异地费；自然日算法与旧单金额、指纹保持不变。
- **`TripController`（C 的模块，已留钩子）**：时分单倒计时改用约定归还时刻 `endAt`，`timeModel = AGREED_TIME`；旧单仍为 `LEGACY_DATE_END`。
- **前端类型**：`web/src/api/order.ts` 的 `Order` 增加 `startAt`、`endAt`、`orderVersion` 可选字段。
- **文档**：业务规则 T18 押金口径与 T19 联算样例更新为 2,500 元（车辆 2,000 + 违章 500）。

## 三、验证记录

在隔离 MySQL 8.4（端口 33188，库 `driveflow_test`）上执行：

```powershell
$env:RUN_MYSQL_TESTS='true'
.\mvnw.cmd -o -B -ntp "-Djacoco.skip=true" "-DforkCount=0" test
```

结果：**106 项通过，0 失败，0 错误，0 跳过**。其中新增：

- `OrderTimeSlotIntegrationTest` 5 项：同日 10:00–15:00 下单（120.00 = 尾段 5×20 + 整备 20）并核对 UTC 落库与 `+08:00` 接口输出、旧自然日单保持 300.00 且时刻为空、12 并发抢同一时段仅 1 单成功、15:00 与整备间隔冲突而 15:30 边界可订、非法时段/跨表单/非半小时/越界/营业时间外均 400、到取车截止自动过期释放并可重订。
- `PricingRuleValidationTest` 新增 4 项：联算样例 1,255.00、不足一天 150.00、尾段封顶 360.00（加整备共 380.00）、跨整周末 989.00（969 + 整备 20）。
- 既有 97 项（订单并发、审批、交接、结算、权限、消息、车辆、驾驶资格等）全部通过。

## 四、尚未包含（A 后续任务）

- 前端 `BookingView` 的半小时时段选择与 `OrdersView`/`OrderDetail`/`TasksView` 的时间展示（本轮只更新了 `order.ts` 类型）。
- A2 下单/审批后的支付、押金、驾驶资格校验与未支付到期释放（依赖 D 的 PR #43 收银台合入）。
- A3 取车前改单、A4 在租续租、A5 故障换车（`order_version` 已预留在表中供变更使用）。
- 时分单的超时补收（`HandoverService` 现仍按自然日计算，由 D2 按 `Row.endAt()` 与 `graceMinutes`/`overdueHourRate` 实现）。
