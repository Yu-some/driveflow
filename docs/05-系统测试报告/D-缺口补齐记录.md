# D 缺口补齐记录（对齐分工原文与 T18–T21）

迁移 `V15__d_completion.sql`（V11 为 D 剩余项、V12 为 B 套餐优惠、V13 为 B 门店地图、V14 为 C 券包，版本号顺延；在 PR #48/#49 基础上补齐上一轮记录的缺口）。

## D2
- 抽出 `HandoverForm.vue`（交接表单）与 `OrderBillPanel.vue`（账单组件），`OrderDetail.vue` 改为复用二者；`settlement.ts` 增加账单 PDF 下载，`handover.ts`/交接表单支持油电读数。
- `OrderData.Receipt` 增加 `energyLevel`，订单详情交接凭证展示油电值；`DashboardView.vue` 补充口径说明（营收只计结算单，押金与租后扣款单列）。
- `handover.accepted_at` 记录实际验收入库时刻：整备未完成（`accepted_at + prep_minutes`）前 `Availability.blockedAt` 阻止新车预订，交车前检查也改用验收时刻。

## D3
- `StoreDesk.vue` 增加“自助复核”页签：`SelfReviewPanel.vue` 展示待复核自助还车申请、提交时刻、里程/油电/车位/车况，**出车凭证照片与用户归还照片前后对照**，支持通过并转维保、通过并计费、退回补件（退回原因必填）；附带门店自助能力开关配置（总部可见）。
- 门店接口 `/stores` 返回 `selfCheckout/selfReturn` 能力。
- 自助取还**同时支持旧自然日订单与时分订单**。
- 增加模拟失败演练：`simulateFailure=true` 时 `409 UNLOCK_FAILED / LOCK_FAILED`，不出车、不落记录；前端表单提供演练勾选。
- 交接/复核流程记录 `accepted_at`：自助还车复核通过后按提交时刻计费，车辆须待实际验收入库时刻起完成整备才恢复可租。

## D4
- 新增 `GET /orders/{id}/contract.pdf`：后端直接生成 PDF 文件（内置 STSong-Light 中文字体，无新增依赖）；`GET /orders/{id}/bill.pdf` 下载模拟账单 PDF（应收、净已付、差额、结算凭证、押金口径与资金流水）。
- `order_change` 增加 `old_start_at/old_end_at/old_return_store_id/old_vehicle_id`：按版本查询合同时可还原历史取还时刻、还车店与车辆（当前版、初始版、各生效变更版本）。
- `OrderTimeline` 对用户展示 `SELF_RETURN_REJECT/CHANGE_REJECT/EXTEND_REJECT/SELF_RETURN_APPROVE` 等原因。
- 文档访问沿用订单可见性（本人、订单授权门店、总部）。

## D5
- `payment_entry` 新增 `DEDUCT` 押金扣款流水；租后车损/违章决定 `DEDUCT` 时按 `orderId:CASE:caseId` 记录扣款流水，可追溯到订单、经办人与处理人。
- 押金联动：归还后未结算阶段，按事项类型从对应押金（车损扣车辆押金、违章扣违章押金）扣减；解押只释放剩余部分（示例：2500 − 扣款 200 → 车辆押金释放 1800、违章押金 500）。存在待处理租后事项时结算返回 `409 AFTER_RENTAL_PENDING`；无异常按约全额解冻。
- 押金明细/账本余额扣除已扣款金额；`PaymentDesk` 显示“押金扣款（租后事项）”流水类型。
- 租后事项证据图片与自助提交照片在订单面板中通过 C 的文件授权预览展示。

## 其他
- 换车生效时写入 `handover` 的 `SWAP` 凭证（记录原车→替代车、经办人、确认原因与原因文本），订单时间线/交接凭证展示“换车交接”。

## 验证
- 隔离 MySQL 8.4（`driveflow_test`，Flyway 自动执行 V12）：后端全量 **127 项通过，0 失败、0 跳过**。
- 新增/扩展测试：`gapsClosedPrepDeductionLegacySelfPdfAndSimulatedFailure` 覆盖模拟解锁失败不留记录、整备未完成阻塞可租与整备完成后恢复、租后未处理阻塞结算、扣款 200 后押金余额 2300、结算释放 1800+500 两条流水、合同/账单 PDF、旧自然日订单自助取还；`OrderChangeIntegrationTest` 适配换车凭证清理。
- 前端 `npm run typecheck`、`npm run lint`、`npm run build` 通过。

## 说明
- 合同/账单 PDF 使用 PDF 内置中文字体 CMap，依赖阅读器自带中文字体支持；界面“查看/打印当前租赁单”的 HTML 版本仍保留。
- 租后扣款为模拟台账流水，不接真实支付/发票。
