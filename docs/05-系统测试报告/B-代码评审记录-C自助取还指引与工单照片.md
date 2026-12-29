# 代码评审记录：C 自助取还指引与工单照片

- 评审人：B（车辆与计价；B 是 C 的非作者评审人）
- 评审日期：2026-12-29
- 评审对象：PR #62 `feat/c-self-service-guide-workorder`，作者 yxz213（C），head `b92e51b`，基于 `main 392a502`；包含提交 `ff9ae49`（功能）、`563f3ce`（合并 main）、`b92e51b`（文档/迁移号记录）。
- 方式：静态只读评审 `OrderPickupGuides`、`OrderDocuments`、`ServiceRequestService`、`TripController`、`FileStorageService/UserFileController`、前端取车指引/工单照片/租后关联入口、迁移与集成测试；评审时 GitHub Actions 检查为 in_progress。评审提出阻塞问题后，B 在修复分支 `fix/pickup-guide-read-gate` 提交 `ec1bd17` 修复并完成本地回归测试，修复已由 PR #65 合入 main（合并提交 `76d4744`）。

## 一、结论

**通过（原阻塞问题已修复并合入 main）。** 评审时发现 1 个阻塞问题（见第二节），已由 B 在 `ec1bd17` 修复并经 PR #65 合入 main；其余照片权限、工单授权、租后关联、迁移和测试设计未发现阻塞问题。

## 二、原阻塞问题（已修复）：取车指引的读取门槛与状态不符

位置：`server/src/main/java/com/driveflow/modules/order/OrderPickupGuides.java` 的 `ownerCanView(long orderId, Row row)` 与 `guide(...)`。

评审时的实现：

```java
private boolean ownerCanView(long orderId, Row row) {
    if (row.status() != OrderStatus.APPROVED && row.status() != OrderStatus.RENTING
            && row.status() != OrderStatus.RETURNED && row.status() != OrderStatus.SETTLED) return false;
    boolean hasPayments = db.sql("SELECT EXISTS(SELECT 1 FROM payment_entry WHERE order_id=?)")
            .param(orderId).query(Boolean.class).single();
    if (!hasPayments) return true;
    return db.sql("""
            SELECT EXISTS(SELECT 1 FROM payment_entry WHERE order_id=? AND kind='PAY' AND status='SUCCESS')
            """).param(orderId).query(Boolean.class).single();
}
```

问题有两点：

1. **未付款也能查看**：订单已批准但还完全没有 `payment_entry` 时，`hasPayments=false` 直接 `return true`，本人即可读取具体车位和操作说明。这与需求/接口约定「车辆取车指引仅向待取车且已满足付款、押金条件的本人和取车经办方开放」不符。现有集成测试只覆盖了“存在一条失败 PAY 流水 → 403”，没有覆盖“APPROVED 且尚未产生任何流水”的情况，因此没有暴露该缺口。
2. **取车资格失效后仍返回**：`ownerCanView` 允许 `RENTING`、`RETURNED`、`SETTLED` 状态的本人读取取车指引；接口约定要求「用户在取车资格失效后刷新详情时不再收到取车指引」。取车后/归还后再返回具体车位也不符合最小暴露原则。`guide` 的管理端分支只校验了取车店/总部权限，也未限制订单仍处于待取车阶段。

**建议修复**

- 本人可见条件收敛为：订单 `APPROVED`（待取车）+ 已满足模拟支付/押金条件；取车后（`RENTING`/`RETURNED`/`SETTLED`）返回 403/404，不再返回取车车位。
- 对走模拟支付的新单，要求存在 `kind='PAY' AND status='SUCCESS'` 的成功首付，并建议同时核对押金已冻结或已按免押规则处理（可按 `payment_entry` 的成功 PAY/WAIVE/FREEZE 事实判断，具体复用 D 的支付口径）。
- 若确实要兼容旧自然日单（没有模拟支付流水仍允许查看），请仅对旧单显式放行并写清条件，不能把“任何没有 payment_entry 的 APPROVED 订单”都当成旧单；新单在未付款时创建后同样没有流水。
- 管理端 `guide` 也应只向取车店或总部开放待取车阶段的指引；交车完成后不再返回具体车位。
- 补集成测试：
  - APPROVED 且无任何 payment_entry → 403 `PICKUP_GUIDE_LOCKED`；
  - 仅有 FAILED 流水 → 403；
  - 成功首付且押金满足 → 200；
  - 订单变为 RENTING/RETURNED/SETTLED 后本人刷新 → 不再返回取车指引；
  - 取车店/总部可读、还车店/无关店/他人 403/404。

**修复与验证结果（已合入 main）**

- 修复提交 `ec1bd17`（PR #65，合并提交 `76d4744`）修改 `OrderPickupGuides`：注入现有 `OrderPaymentPort`，本人可见条件收敛为 `row.status() == OrderStatus.APPROVED && payments.paidAndDeposited(row.id())`（成功首付 + 车辆押金 FREEZE/WAIVE + 违章押金 FREEZE）；管理端仅在 `PENDING`/`APPROVED` 阶段可读，其余状态返回 403 `PICKUP_GUIDE_LOCKED`。
- `MultistoreAccessIntegrationTest.pickupGuideIsOrderScopedAndOpensOnlyAfterPayment` 补充断言：APPROVED 且无任何 `payment_entry` → 403 `PICKUP_GUIDE_LOCKED`；仅失败 PAY → 403；仅 PAY 成功但押金未满足 → 403；成功 PAY + WAIVE 2000 车辆押金 + FREEZE 500 违章押金 → 200；订单进入 `RENTING` 后本人与取车店 → 均 403。
- 本地验证：隔离 MySQL 8.4 空库应用 18 个迁移到 v26（无新增迁移）；完整后端测试 155 项全部通过（0 失败、0 错误、0 跳过，BUILD SUCCESS）。

## 三、其余确认到位的部分

1. **工单照片权限**：新增 `SERVICE_REQUEST` 用途，`/api/v1/me/files` 只允许 `USER` 上传本人 `HANDOVER` 或 `SERVICE_REQUEST` 图片；`requireServiceRequestPhoto` 校验上传者、用途、文件真实存在；`download` 对 SERVICE_REQUEST 照片返回本人、订单当前取车/还车店、原受理店 `sr.store_id` 和总部可读，无关店/他人 404；工单创建限本人在租订单且照片归属本人，单次最多 6 张并去重，照片关联与工单在同一事务写入。测试覆盖本人可读、他人/无关店 404、取车店/接收店可读。
2. **服务工单租后回查**：`TripController.trip` 对 RENTING/RETURNED/SETTLED 本人开放读取，RETURNED/SETTLED 不能再提交新工单，只能回查既有进度和照片；`TripView` 对应隐藏提交表单和倒计时，显示“未结工单数”。越权他人 404，符合 T20 租后仍可查。
3. **租后关联入口**：`GET /admin/orders/{id}/after-rental-targets` 只对订单可见且有权限的门店/总部开放，并在服务层 `requireStore(row.returnStoreId())` 限制到还车店/总部；返回该订单的交接凭证与服务工单选项，前端登记租后事项时可关联 handoverId/serviceRequestId，未放宽原有金额/证据规则。
4. **迁移**：`order_pickup_guide` 以订单主键一对一、外键级联；`service_request_photo` 复合主键防重复关联、级联；`file_asset` 的 scope CHECK 正确从 `chk_file_asset_scope` 重建以纳入 `SERVICE_REQUEST`（与 V4 的约束名一致）。
5. **测试与文档**：`MultistoreAccessIntegrationTest` 新增两组长用例覆盖取车指引的 403/404/200 与付款门槛（但缺少上面阻塞项的无流水/取车后场景）、工单照片上传/授权/返回/租后 targets/trip 回查；文档同步接口、数据字典、需求矩阵、过程记录。

## 四、非阻塞建议

- `FileStorageService.download` 对 SERVICE_REQUEST 照片除原受理店 `sr.store_id` 外还允许订单当前的取车店和还车店读取；若后续改还车店，新还车店也能看到改店前由原受理店处理的旧工单照片。是否过宽需确认；若按 T20「改店不转移请求」，建议只保留原受理店 `sr.store_id`（加本人/总部）最小授权。
- `ServiceRequestsView` 与 `TripView` 对多张照片预览是串行 `await` 加载，单页工单多时可能较慢，可并行 `Promise.all` 提升体验。
- PR 同时把 `order_reminders` 迁移改名到 V25 并新增 V26 指引/照片表；全新空库可按顺序应用，但已应用过旧迁移号的本地开发库需要 reset/repair，合并前请在干净库复跑 Flyway 并在团队内提醒重置测试库。

## 五、未覆盖 / AI 使用说明

- 本评审为静态代码与测试阅读；评审时 PR #62 的 CI 为 in_progress。阻塞项的修复已由 B 在隔离 MySQL 8.4 上跑完整后端测试验证（155 项全部通过，18 个迁移到 v26）；未运行前端构建，页面人工走查（取车指引保存/付款后解锁、工单照片选择与预览、租后关联下拉）未做。main 上合并提交 `76d4744` 的 CI 状态以 GitHub Actions 实际运行结果为准。
- 评审记录由 AI 助手辅助梳理调用链与证据，B 本人需人工复核后作为正式评审意见提交。
