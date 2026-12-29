# 代码评审记录：租车升级计价方法

- 评审人：B（车辆与计价；按分工对 A 的 `BookingPricing` 增量做交叉评审）
- 评审日期：2026-12-29
- 评审对象：
  1. 已合入 `main` 的 A1 提交 `15ba846` / 合并提交 `0061874`：`BookingPricing.routeAt`、`calculateTimed`，以及 `OrderService.price` 对它们的调用；
  2. 已合入 `main` 的 PR #46（原 `feat/3-rental-completion`，`d260763` / `a4e44a7`）中的 `BookingPricing.routeRenewal`、`timed(..., chargePrep)` 重构，以及 `OrderChanges` 对 `routeAt/routeRenewal` 的调用。
- 方式：分支未合入时先静态只读评审方法与调用链；随后在 `main 0061874`、最新 `main d1ecf6f` 的工作区副本中合入 B 的统一实现并运行自动测试。未修改 A 的分支。

## 一、结论

**有条件通过。** 三个方法的业务思路与计费口径正确；B 已在自己的续作补丁中保留 A 的方法签名并统一到一套分段算法，同时补上真实押金。`routeRenewal` 已随 PR #46 合入 `main`，在最新 `main d1ecf6f` + B 补丁上 `OrderChangeIntegrationTest` 5 项全部通过。仍有一项需 A 配合：真实下单/改单入口要传承租人 `userId` 才能识别模拟免押；另请 A 确认总租期上限校验。

## 二、逐方法评审

### 1. `routeAt(Vehicle, OffsetDateTime, OffsetDateTime, Long pickup, Long destination, Long planVersionId)`

**原实现确认正确的部分**
- 入口先校验 `LISTED` 与取车店是否为车辆当前店，再取当前生效计价版本（`latest(true)` 加锁）与保障方案版本，符合 A 方锁定后复算的约定。
- 时分计算委托给 `calculateTimed`，没有绕开订单占用判断；A 的 `OrderService.price` 在调用前已做 `Availability.validateTime` 与取还门店营业时间校验。

**阻塞项（B 已补，合入 B 补丁即可解决）**
- 原实现返回的 `Quote.deposit` 恒为 `null`，而 T18/T19 联算样例与 A/D 最终押金口径要求车辆押金 2000 元、违章押金 500 元/单。D 的账单/收银台拿不到真实押金，只能写死演示值。
- B 已实现：车辆押金 2000 + 违章押金 500；经 C 的 `DriverLicenseService.eligibility` 判定具备模拟免押资格时只免车辆押金。`Quote.deposit` 未免押 `2500.00`，免押 `500.00`，押金单列不计入 `payable`，但计入报价指纹。

**需 A 配合的修改**
- 6 参 `routeAt` 无法知道当前承租人，等于始终按未免押 2500 处理。B 已额外提供 7 参 `routeAt(..., Long userId)`；A 的 `OrderService.price` 当前调用 6 参版本，应改为把当前下单/试算用户 id 传入 `routeAt`。否则 `/quotes`、`/orders` 对已认证免押用户仍会冻结 2500，且与 B 的 `POST /pricing/quotes`（已传 `actor.id`，返回 500）指纹不一致。
- PR #46 的 `OrderChanges` 在改单试算（约第 266、334 行）同样调用 6 参 `routeAt`，应传入该订单承租人 id，否则改单后押金会按未免押 2500 重算，无法保留模拟免押用户的 500 押金口径。
- 建议 A 的订单层直接透传 `userId`，不要在订单层另抄一份免押判断，免押口径只保留在 C 的资格服务与 B 的押金计算一处。

### 2. `calculateTimed(Vehicle, Instant, Instant, Rate, Plan, long pickup, long destination, BigDecimal relocation)`

**结论：通过（B 已去重）**
- A 的 24 小时分段取起点北京星期、尾段每开始一小时计费并按该段日价封顶、保障每开始 24 小时计一天、每单一次整备费、异地费只一次，以及分项合计等于应付，均与 T16/T19 一致。
- 非半小时边界、少于 30 分钟或超过 90 天返回 `INVALID_TIME_RANGE`。
- B 保留该静态方法签名但改为委托给统一分段实现，避免 A、B 两套时分算法日后在尾段标签、折扣、押金或边界上分叉。A 在 `PricingRuleValidationTest` 新增的 4 项时分算例在最新 `main` + B 补丁上全部通过。
- 非阻塞观察：原实现不校验取车时刻是否在未来/是否在营业时间内，它是纯计算函数，依赖调用方 `Availability` 校验；B 的 `routeAt`/`route` 入口自身也做了半小时边界、时长与营业时间校验，不降低原有保证。

### 3. `routeRenewal(Vehicle, long pricingId, Long planVersionId, OffsetDateTime from, OffsetDateTime to)`（已随 PR #46 合入 main，已运行验证）

**结论：通过**
- 按原订单 `pricing_id` 读取旧计价版本并 `FOR SHARE`，避免续租时误用新发布的费率；保障按版本 id 可读取已停用的历史方案，符合“续租沿用原方案及单价”的规则。
- 仅对 `[原约定归还, 新约定归还)` 新增时段计租金与保障，标志 `chargePrep=false` 且异地费为 0，不重复收取整备费与原异地费；增量报价不追加押金，原押金保留在旧报价，符合续租只补增量、押金不重复冻结的约定。
- 指纹纳入 `chargePrep` 标志，可区分同长度普通订单与续租增量，避免两类报价指纹碰撞。
- B 已将同签名 `routeRenewal` 合入统一实现（参数校验复用 B 的半小时边界/时长校验，内部按旧版本与历史保障算新增分段）；最新 `main d1ecf6f` 上 `OrderChanges` 已调用该统一实现，`OrderChangeIntegrationTest` 5 项全部通过，证明续租增量、改单与后续订单流程兼容。

**仍需 A 确认**
- 总租期不得超过 90 天、新归还时刻须晚于原归还时刻且租期变更仅允许在租未到期时发起，这些约束需由 A 的 `OrderChanges` 服务在锁内校验；`routeRenewal` 自身只校验增量分段 30 分钟至 90 天，未校验“原起始到新截止”的总上限。
- 增量 `Quote` 的 `pickupStoreId/returnStoreId` 为占位 0、`deposit` 为空，仅用于增量计算；若 A 将该增量对象直接落库或展示，应使用合并后的完整报价或补上原取还店信息。

## 三、验证记录

- 基线：GitHub 最新 `main d1ecf6f`（含 A1 `15ba846`、PR #46 改单续租换车 `d260763/a4e44a7`、PR #47 C5 会员前端、PR #48 D 收银台与 `V10__simulated_payments.sql`）。
- B 统一实现后工作区隔离 MySQL 8.4 空库实测：
  - Flyway 应用 12 个迁移（V1–V12），到 v12；
  - 完整后端测试：`Tests run: 141, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`；
  - 其中 A 的 `OrderTimeSlotIntegrationTest` 5 项、`OrderChangeIntegrationTest` 5 项、`PricingRuleValidationTest` 17 项全部通过；D 的 `TimedSettlementIntegrationTest` 3 项、`DModuleIntegrationTest` 31 项、`SettlementRulesTest` 3 项全部通过；
  - B 新增/补充：`TimePricingTest` 10 项、`PromotionPricingTest` 5 项、`BRentalUpgradeIntegrationTest` 2 项全部通过；
  - 前端 `npm run build`（含 `vue-tsc`）通过。
- 未验证：D 收银台/押金解冻页面的学生人工走查与真实并发补退专项测试（其自动化用例已随 PR #48 合入并通过）、A 的 7 参 `routeAt(..., userId)` 透传尚未在真实订单入口实现。

## 四、给 A/D 的处理清单

| 对象 | 动作 | 性质 |
| --- | --- | --- |
| A | 合入 B 的 `BookingPricing` 统一实现（或 rebase 后采用 B 的 `routeAt/routeRenewal`） | 阻塞真实押金与去重 |
| A | `OrderService.price` 与 `OrderChanges` 调用 7 参 `routeAt(..., userId)`，透传当前承租人 | 阻塞免押用户在真实下单/改单生效 |
| A | 确认 `OrderChanges` 的总租期上限校验与增量占位字段处理（续租运行测试已随 PR #46 合入并通过） | 联调项 |
| D | PR #48 已合入 `V10__simulated_payments.sql` 与 `PaymentService`；继续与 B 的真实押金字段及 A 的订单入口做业务对账 | 联调项 |
| A/D | 变更差额补退、取消退款解冻与 `payment_entry` 业务键避免双重记账 | 联调项 |

## 五、AI 使用说明

本评审记录由 AI 助手辅助梳理调用链、整理检查项并执行自动测试，结论基于实际读取的提交差异、源码与测试输出。B 本人仍需人工复核关键业务口径后再作为正式评审意见提交；未执行的部分（资金并发、D 侧实现、页面人工走查）已明确标注，不冒称已验证。
