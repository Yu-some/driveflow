# B 租车功能升级续作实施与验证（2026-12-29）

基线：最新 `origin/main` `d1ecf6f`（已包含 A 的 PR #45 时分订单与押金口径、PR #46 改单续租换车与 A1 前端、C 的 PR #47 会员中心前端、D 的 PR #48 收银台与模拟支付 V10；B 续作已重新集成到最新 main，并解决与 PR #46 `BookingPricing`、PR #47 `PortalHome.vue` 的文本合并，最新 main 上已重新实测）。

## 一、本次交付内容

| 任务 | 本次实现 | 主要文件 |
| --- | --- | --- |
| B1 选车与总价 | 保留基线已有的能源/挡位/座位/行李筛选、同车型可租数量、自然日整段预计总价；`GET /vehicles` 新增 `startAt/endAt`，调用 A1 的 `Availability.validateTime/validateBusinessHours/blockedAt` 做时分占用筛选，并按页调用 `estimateAt` 批量计算整段总价；`vehicle.ts` 的 `fleet` 支持传时分。`PortalHome.vue` 新增「自然日租 / 分时预约」切换、取还日期与半小时时刻选择（北京时间 +08:00），带 startAt/endAt 检索、门店可租数刷新与跳转；`BookingView.vue` 识别 query 的 startAt/endAt 自动进入分时模式并回填对应日期时刻。集成测试验证时分检索列表 totalPrice=1255.00 与确认页一致 | `VehicleCatalog.java`、`BookingPricing.java`、`vehicle.ts`、`PortalHome.vue`、`BookingView.vue` |
| B2 小时费与分项 | `BookingPricing.route(Vehicle, OffsetDateTime, OffsetDateTime, ...)`：半小时边界与 30 分钟–90 天校验、营业时间校验、按段起点星期取日价、每开始 24 小时计保障、每开始小时尾段费并按该段日价封顶、长租折扣仅作用于完整日、每单一次整备费、异地费；报价指纹覆盖时刻/费率/方案/分项。保留 A1 最新 main 的 `routeAt`、`calculateTimed` 兼容入口并统一委托给 B 的分段算法，A 的订单与测试无需改调用即可使用同一计价。按 A/D 最终口径实现真实押金：车辆押金 2,000 元（凭 C 的模拟免押资格可免）+ 违章押金 500 元/单（不参与免押），`Quote.deposit` 未免押 2,500.00、免押 500.00，并计入报价指纹 | `BookingPricing.java`、`PricingQuotes.java` |
| B3 改单与续租 | `modify` 按替代行程重算并与成交快照对比；`extend` 从原约定归还时刻另段计租与保障，沿用成交计价与保障版本，不重复收整备费、原异地费；`ChangeQuote` 返回版本、15 分钟有效期、`delta`、`newTotal`、增减项；`POST /api/v1/pricing/change-quotes` 为 B 的独立试算入口；超时费按宽限、每开始小时、每 24 小时封顶一份成交基础日租 | `BookingPricing.java`、`PricingQuotes.java`、`QuoteDiff.vue`、`pricing.ts` |
| B4 地图与附近门店 | 门店增加虚构经纬度、类别（城市/机场/高铁）、自助取还能力、通用取还指引；公开列表返回，总部通过既有保存接口维护；前端新增地图示意+列表选店、城市/名称搜索、类型/自助筛选、授权后本机计算距离、电话与导航、人工办理标识；定位失败或地图无坐标门点时仍可列表选店。新增 `GET /api/v1/stores/availability`（支持 `startAt/endAt` 或 `startDate/endDate` 窗口与可选 `returnStoreId`），与 A 的 `Availability.blockedAt/blocked` 共用占用、整备、逾期与异地尾单判断，只返回各店当前可租数量；`StoreMap.vue` 在门店卡与地图标记显示「当前可租 N 辆」，时间/门店变化自动刷新，接口失败降级为不显示数量不影响选店 | `V13__store_map_and_self_service.sql`、`StoreController.java`、`StoreMap.vue`、`StoreConfigView.vue`、`stores.ts`、`storeConfig.ts`、`PortalHome.vue` |
| B5 套餐与优惠 | 新增套餐表、优惠券规则表；优惠引擎按「长租档位折扣 → 套餐折扣 → 优惠券抵扣」顺序逐项计算并重算指纹；提供公开/管理端规则查询与总部保存接口；管理页增加套餐与优惠券规则配置；选车页展示可选套餐并新增最多 3 辆车的对比表 | `V12__packages_and_coupon_rules.sql`、`PromotionPricing.java`、`Promotions.java`、`PromotionAdmin.vue`、`PricingRuleView.vue`、`PortalHome.vue`、`pricing.ts` |

## 二、算例与测试

新增单元测试：

- `TimePricingTest`：T19 联算 1,255.00 / 1,375.00 元、同日 5 小时 150.00 元、跨周末 72 小时、尾段封顶、7 个完整日长租、保障按开始 24 小时进位、跨时区偏移归一、超时 0/20/40 元与 24 小时封顶 300/500/600 元、不免押押金 2,500.00 / 免押 500.00 且不改变应付但改变指纹。
- `PromotionPricingTest`：周租套餐后新客立减与 95 折券的逐项复算（1,998.00 长租折后租金再减套餐 39.96、券 100.00，最终应付 1,878.04 元）、门槛不足拒绝、未持券拒绝、过期券拒绝、原报价不被修改。
- `BRentalUpgradeIntegrationTest`：真实 Spring Boot + MockMvc + MySQL 8.4 集成测试。在最新 main 上验证 Flyway V1–V12、`GET /vehicles` 时分检索返回测试车且 `totalPrice=1255.00` 与确认页一致、同时传日期与时刻返回 400 `INVALID_FILTER`；`POST /pricing/quotes` 时分报价 1,255.00 元且不免押承租人 `deposit=2500.00`、写入 C 的已认证模拟免押资格后同一行程 `deposit=500.00` 且应付不变、指纹变化；`POST /pricing/change-quotes` 续租增量 330.00 元/合计 1,585.00 元且不重复收整备费与异地费、改还车店差价 −200.00 元、周租套餐报价 1,978.04 元、超时费边界；验证门店坐标/类别/自助能力公开读取、经纬度不成对返回 `INVALID_STORE_LOCATION`、公开优惠目录、总部管理目录权限、非法折扣率券拒绝与套餐保存。

实际执行：

```powershell
# 工作区副本 server 目录（隔离 MySQL 8.4，127.0.0.1:3307，空库 driveflow_test）
$env:DB_HOST='127.0.0.1'; $env:DB_PORT='3307'; $env:DB_NAME='driveflow_test'; $env:DB_USER='root';
$env:DB_PASSWORD='***'; $env:RUN_MYSQL_TESTS='true'; $env:JWT_SECRET='***'

.\mvnw.cmd -q "-Dtest=TimePricingTest,PricingRuleValidationTest,PromotionPricingTest" test
# 结果：exit 0，TimePricingTest 10 项、PricingRuleValidationTest 17 项（含 A 新增的 4 项时分算例）、PromotionPricingTest 5 项全部通过

.\mvnw.cmd -q "-Dtest=BRentalUpgradeIntegrationTest" test
# 结果：exit 0，2 项集成测试通过

.\mvnw.cmd test
# 结果：Flyway 从空库应用 12 个迁移（V1–V12，now at version v12）；Tests run: 141, Failures: 0, Errors: 0, Skipped: 0；BUILD SUCCESS（含 D 的 TimedSettlementIntegrationTest 3 项、DModuleIntegrationTest 31 项）
# 包含 A 的 OrderTimeSlotIntegrationTest 5 项、B 的 BRentalUpgradeIntegrationTest 2 项、其余原有模块回归全部通过。
# 追加时分列表断言后单独重跑 BRentalUpgradeIntegrationTest 2 项通过；随后前端 npm run build 通过。
# 备注：受限沙箱不放开权限时 Mockito 无法自附加，需在正常本机终端或放宽子进程权限运行。

# 工作区副本 web 目录（正常本机终端执行）
npm run typecheck
# 结果：exit 0，vue-tsc 通过

npm run build
# 结果：exit 0，vue-tsc 通过，Vite 生产构建完成（dist 生成）。
```

## 三、仍需联调的事项（不冒称已完成）

1. **A1 前端与 B1 时分检索**：最新 main 已合入 A 的 `start_at/end_at/order_version`、`Availability` 时分占用、`/quotes`、`/orders` 时分下单与 PR #46 `BookingView.vue` 分时面板；B 的 `VehicleCatalog` 列表已接 `blockedAt` 与 `estimateAt`，`PortalHome.vue` 已补自然日/分时切换、取还半小时时刻与带 startAt/endAt 的查询/跳转，`vehicle.ts` 支持时分；B 同时让 `BookingView.vue` 能读取 query 的 startAt/endAt 自动进入分时模式并回填时间，避免从时分列表点进确认页时回落到自然日。日历服务仍为日级可用性，精确时段以报价与提交校验为准。
2. **A2–A5 订单与变更入口**：PR #46 已把 `OrderChanges`、V9 `order_changes`、订单级改单/续租/换车接口与前端合入 main；A 的 `OrderChanges` 调用 B 统一后的 `routeAt`/`routeRenewal`，`OrderChangeIntegrationTest` 5 项通过。剩余衔接：`OrderService.price` 与 `OrderChanges` 目前仍以 6 参 `routeAt`（无 userId）试算，真实下单/改单的模拟免押需 A 改传当前承租人 id；差额补退等资金动作按 A/D 的支付迁移联调。
3. **C5 券包与 A 核销**：`PromotionPricing.apply` 只接受 C 校验后的本人可用券码白名单，并只计算金额与指纹；用户领券、并发占用、核销、取消返还仍由 C/A 的入口实现，本次未新增用户券表或绕过订单直接写状态。
4. **押金与 D 的对接**：B 的 `Quote.deposit` 已返回应冻结押金合计（未免押 2,500.00，含车辆押金 2,000.00 + 违章押金 500.00；具模拟免押资格因 `DriverLicenseService.eligibility(..., "").depositFreeEligible()` 生效时只冻违章押金 500.00），押金单列不计入 `payable`。A 在真实 `POST /orders` 调用 `route(..., userId)` 重算并保存快照即可透传；D 的支付流水仍按自己的 `PaymentService` 记录车辆押金 FROZEN/WAIVED 与违章押金 FROZEN 明细。续租增量报价不重复冻押金；免押资格变化会令报价指纹变化。D 结算时还可调用 `BookingPricing.overdueFee(ruleVersion, dailyPrice, agreedEnd, actualReturn)`，油电与车损仍只作交接证据，不自动扣款。
5. **迁移版本号与合入修复**：最新 main 已包含 V8（A 时分字段）与 V9（A order_changes）；D 的 PR #48 把模拟支付迁移命名为 `V10__simulated_payments.sql`；D 的 PR #49 已占用 `V11__d_remaining.sql`，本交付门店地图原 `V11__store_map_and_self_service.sql` 合入后与它冲突，因此顺延改名为 `V13__store_map_and_self_service.sql`，并删除与 D 重复的 `self_pickup`/`self_return` 列定义（统一由 D 的 V11 创建）。套餐与优惠规则为 `V12__packages_and_coupon_rules.sql`。D 的 V11、B 的 V13 与 `SelfHandoverService` 统一使用 `self_pickup`/`self_return` 列，自助服务接口仍保留 `selfCheckout` 响应字段；修复后空库 V1–V13 共 13 个迁移连续迁移，后端全量测试见修复提交。

## 四、AI 使用说明

本次代码与文档由 AI 助手在本地工作区副本中生成和修改，已执行计价单元测试、前端类型检查与构建、隔离 MySQL 8.4 集成测试和启用 MySQL 的完整后端测试；未操作 GitHub 远程仓库，未修改 `D:\1-综合软件工程实验\repo`。合入前仍需团队成员人工核对业务规则并完成 A/C/D 联调验收。

## 五、B 对 A 的 `BookingPricing` 方法评审

- `routeAt`：A1 在 main 的入口在锁车后校验 LISTED/取车店、取当前生效版本、保障方案版本，逻辑正确；原实现 `Quote.deposit=null` 且与 B 的时分分段算法重复。B 保留该签名并统一委托给 `route(...OffsetDateTime...)`，返回真实押金；另新增带 `userId` 的 7 参重载，A 的真实 `/quotes`、`/orders` 应传入当前承租人 id，C 的模拟免押资格才能让 `Quote.deposit` 从 2500 变为 500（否则 6 参 routeAt 始终按未免押 2500）。
- `calculateTimed`：A 原静态实现的业务口径（24 小时段起点星期取日价、尾段开始小时费封顶该段日价、保障每开始 24 小时一天、一次整备费、异地费、分项合计等于应付）正确；B 保留方法签名并委托统一分段实现，非法时长/非半小时边界仍抛 `INVALID_TIME_RANGE`，A 的 4 项算例与 B 新增算例全部通过。
- `routeRenewal`（已随 PR #46 合入 main）：只对 `[原约定归还, 新约定归还)` 另段计租与保障，按成交 `pricing_id` 读取旧计价版本（FOR SHARE），保障按版本 id 可读已停用历史版本，不收整备费、不收原异地费，增量 Quote 不带押金；口径正确。B 已把同签名实现合入统一 `BookingPricing`，最新 main 上 `OrderChangeIntegrationTest` 5 项使用 B 的 `routeRenewal` 通过，证明续租增量、改单、回滚与既有订单流程兼容。
- 仍待 A/D：`OrderService.price` 与 `OrderChanges` 的 6 参 `routeAt` 调用应改为传入当前订单/承租人 id 的 7 参重载，否则模拟免押的真实订单/改单报价仍按未免押 2500；D 的 PR #48 已合入 `V10__simulated_payments.sql` 与 `PaymentService`，本次全套测试通过；免押/违章押金在真实订单入口的最终业务对账仍由 A/D 联调确认。
