# 代码评审记录：C5 用户券包与 C 的跟进功能

- 评审人：B（车辆与计价；按分工 B 是 C 的审查人）
- 评审日期：2026-12-29
- 评审对象：
  1. PR #53（提交 `b197efb`，已合入 main）：C5 用户券包与持券资格接口，包括 `user_coupon` 迁移、`CouponWalletService`、`CouponController`、会员中心「我的券包」；
  2. PR #55（提交 `1d7e104`，已合入 main）：C1/C2/C3 跟进，包括驾驶资格摘要、到期/逾期提醒、行程指引、支付/退款/解冻通知、`order_reminder` 表。
- 方式：只读评审源码、迁移脚本与测试；另参考 GitHub Actions 在 `main 9ba6b0e` 上的成功运行（run 52531026611，success）。未修改 C 的分支。

## 一、结论

**通过，无阻塞问题。** 券包的归属隔离、状态机和占用锁设计正确；提醒的幂等键与单订单独立事务设计正确；新增接口只返回摘要、不泄露证件号和文件。提出三条非阻塞测试建议和一条跨模块集成提醒。

## 二、C5 用户券包（PR #53）

**确认到位的部分**

1. **归属与越权**：`/me/coupons` 与领取接口只允许 `USER` 角色；`myCoupons(actor)` 按 `actor.id()` 查询，`/api/v1/me/coupons` 对总部/门店管理员返回 403；不存在或未知券码返回 404；另一用户看不到本人的券。`eligibleCouponCodes(long userId)` 内部入口不做角色判断，但带 `UserView` 的公开入口先 `userOnly(actor)`，边界清楚。
2. **领取幂等**：`(user_id, coupon_rule_id)` 唯一键保证每位用户每种规则只能领一张，重复领取捕获唯一键冲突转 409 `ALREADY_CLAIMED`；领取时校验规则启用、未过 `valid_until`，未到 `valid_from` 的券允许先领取、计价时再校验生效时间，注释与实现一致。
3. **状态机与占用**：`AVAILABLE → HELD → USED`；`hold` 在事务内 `SELECT ... FOR UPDATE` 锁用户券行，校验订单归属 `COUPON_ORDER_MISMATCH`、已核销/被其他订单占用 `COUPON_NOT_AVAILABLE`、规则启用与有效期；同一订单重复 `hold` 直接幂等返回；`UPDATE ... WHERE status='AVAILABLE'` 再兜底并发；`release` 只返还该订单仍为 HELD 的券，`redeem` 只核销 HELD，USED 后 `release` 不会再返还。
4. **白名单口径**：`eligibleCouponCodes` 只返回本人 `AVAILABLE`、规则启用且在有效期内的券码，并按叠加顺序排序；B 的 `PromotionPricing` 只信任该白名单，金额、门槛、上限与叠加仍由 B 引擎算，边界符合分工。
5. **前端**：会员中心从 `promotions()` 读取生效规则展示可领券，已领券按 `ownedCouponCodes` 标记；`claimCouponByCode` 成功后更新本地券包，失败走 `memberError` 展示；未直接信任前端金额。
6. **测试证据**：`MultistoreAccessIntegrationTest.couponWalletClaimsAreOwnerScopedAndOrderLifecycleHoldsThenReturnsOrRedeems` 覆盖 403/404/201/重复领取 409/他人隔离/幂等 hold/其他订单占用冲突/释放后重新可用/核销后不再 eligible。

**非阻塞建议**

- 现有测试均为顺序调用，未覆盖“两个订单并发抢同一张券”的真实多线程场景；实现上有 `FOR UPDATE` 与条件更新兜底，建议补一条并发用例锁定该保证（同券并发仅一方成功）。
- 未领券用户直接传券码的拒绝目前靠 B 的 `PromotionPricing` 白名单校验；已有 B 集成测试覆盖 `COUPON_NOT_ELIGIBLE`，建议后续补一条“券已过期/规则停用后不可 hold”的集成用例。

**跨模块缺口（不是 C 的代码缺陷）**

- C 的券包接口与状态流转已就绪，但截至目前 main 上 A 的订单提交/改单尚未调用 `hold/redeem/release` 与 `couponCode` 落库（在 A 的待合并 PR #57 中）；因此“真实下单用券→取消返还→结算核销”端到端闭环需等 A 分支合并后复测。

## 三、C 的跟进功能（PR #55）

**确认到位的部分**

1. **到期提醒幂等**：`order_reminder` 以 `(order_id, order_version, kind)` 唯一约束，`OrderReminderService.remindDue` 使用 `INSERT IGNORE` 抢占同一版本/同种提醒，重复扫描不会重复发事件或消息；续租/改单递增 `order_version` 后可按新截止重新提醒。订单状态非 `RENTING` 直接返回，不改变订单主状态。
2. **单订单事务与失败隔离**：`remindDue` 每单独立 `@Transactional` 并 `SELECT ... FOR UPDATE` 锁订单行；`OrderReminderJob.scan()` 对每个订单 catch `RuntimeException` 记 warn，单个坏单不阻断其他订单。
3. **提醒时点**：时分单用 `end_at`，旧自然日单按 `end_date` 次日零点折算截止；距截止 ≤24h 发 `DUE_SOON`，到达/超过截止发 `OVERDUE`，文案包含订单号、约定归还时间与续租/联系门店指引，不泄露敏感信息。
4. **驾驶资格摘要**：`DriverLicenseService.statuses(List<Long>)` 仅返回 `UserLicenseBrief`（状态、是否可租、是否免押、有效期），不返回证件号/文件；`UsersView` 仅对 `USER` 行展示状态与到期提示，失败静默保留页面可用。
5. **支付/退款/解冻通知**：`PaymentService` 与 `OrderPaymentPort` 在首付成功、补款成功、退款/解冻重试成功、取消关闭退款或解冻实际发生后写入订单事件与消息；`refundOnClosed` 只有本次真的产生退款/解冻才通知，重放不重复通知；通知走既有 `OrderEvents` + `OrderNotifications` 事务路径。
6. **测试证据**：`MessagePushIntegrationTest.versionedRemindersSendOncePerOrderVersionAndKind` 覆盖同版本同类型只发一次、版本递增后按新截止重发、逾期类型独立；`DriverLicenseIntegrationTest` 覆盖资格摘要脱敏/权限；main 在 `9ba6b0e` 的 CI success。

**非阻塞建议**

- `DriverLicenseService.statuses` 对每个 userId 分别查询最新提交与当前资格（页面每页 10 个用户，可接受）；若以后账号列表分页放大，建议改为批量查询避免 N+1。
- 提醒测试直接调用 `remindDue`，未验证 `OrderReminderJob.scan` 定时触发路径与单订单异常不影响后续订单；建议补一条 `scan()` 级测试（可手工触发 job bean）。
- `OrderReminderJob` 首次延迟 5 分钟的设计避免测试启动时插入提醒，合理；生产运行依赖调度线程可用，部署时注意保留 `@EnableScheduling`。

## 四、对 A/D 的交接提醒

- 给 A：合入订单用券闭环后，请确保 `book` 在创建订单的同一事务内调用 `couponWallet.hold(userId, orderId, couponCode)`，失败整体回滚；取消/拒绝/过期调用 `release`；改单/续租对券抵扣基数变化需重新试算并处理差额；订单快照保存最终抵扣。
- 给 D：结算完成时调用 `couponWallet.redeem(orderId)`，重复调用幂等；退款/解冻重试不要重复发通知。
- 给 C：券包与提醒实现通过评审；建议补并发抢券与 `scan()` 失败隔离两条测试。

## 五、未覆盖与 AI 使用说明

- 未覆盖：前端页面人工走查（会员中心领券、到期提示展示）、真实并发抢券压测、订单侧用券端到端联调（依赖 A 的 PR #57）；本次评审不把这些标为已验证。
- 本评审记录由 AI 助手辅助梳理代码调用链、整理检查项与证据；结论基于实际读取的提交差异、源码、测试与 GitHub Actions 结果。B 本人仍需人工复核关键业务口径后再作为正式评审意见提交。
