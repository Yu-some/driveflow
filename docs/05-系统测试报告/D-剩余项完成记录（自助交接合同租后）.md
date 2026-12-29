# D 剩余项完成记录：油电读数、自助交接复核、合同发票与租后账务（D2 剩余 + D3–D5）

在 D1 与 D2 超时结算合入（PR #48）之后，于分支 `feat/d-remaining` 完成 D 的其余分工项。迁移为 `V11__d_remaining.sql`。

## D2 剩余
- `handover` 增加 `energy_level`，`HandoverInput` 支持可选油量/电量读数（`65%` 或 `65` 自动补 `%`，非法格式返回 `400 INVALID_ENERGY_LEVEL`）；人工与自助交接都会记录。
- `settlement` 增加 `receivable_amount`（应收）、`net_paid_amount`（净已付）、`balance_amount`（差额，结清为零）；旧单字段为空保持原口径。前端交接对话框增加油电读数输入。

## D3 自助交接与复核
- 门店增加 `self_pickup`、`self_return` 能力开关，默认关闭；接口 `GET /stores/{id}/self-service` 查询、`PATCH /admin/stores/{id}/self-service` 由总部配置（自助服务接口响应仍沿用 `selfCheckout` 字段名）。
- 新增 `self_handover` 表与接口：
  - `POST /orders/{id}/self-checkout`（本人、`Idempotency-Key`）：校验门店已开通、时段窗口、照片归属；模拟解锁后复用订单服务完成出车（资格、付款、押金、库存校验不变），生成正式 OUT 交接凭证与 `SELF_CHECKOUT` 事件。
  - `POST /orders/{id}/self-return`：仅登记申请（`PENDING_REVIEW`，记录提交时刻）与照片资料，**不改变订单状态、不迁移车辆、不生成归还凭证**；同一订单存在待复核申请时拒绝重复提交。
  - `GET /orders/{id}/self-handovers`、`GET /admin/self-returns?status=`、`POST /admin/orders/{id}/self-returns/{submissionId}/decision`。
- 复核：退回必须填写原因，可补交或转人工；通过时若已有正式归还凭证返回冲突，生成唯一 IN 凭证（`occurred_at = 提交时刻`，油电与照片沿用提交资料），按提交时刻计费（含时分超时），异常时可通过 `maintenance=true` 转维保。
- 复核期间与待复核自助还车期间暂停续租（`409 SELF_RETURN_PENDING`）；门店人工办理还车会把待复核自助申请置为 `CANCELLED`，防止重复入库。

## D4 合同、发票与追溯
- `GET /orders/{id}/contract?version=`：输出可打印的模拟租赁单 HTML（浏览器可另存 PDF），包含车辆、门店、约定时刻、费用分项、保障方案与押金口径、历次生效变更及当前/初始版本报价快照；历史版本按当时快照出具，不随新价变化。
- `invoice_request` 表与接口：结算后本人可申请发票（`POST /orders/{id}/invoices`），本人或授权管理员可查看，门店/总部可开具或拒绝（`POST /admin/orders/{id}/invoices/{invoiceId}/decision`）。
- 历次改单/续租/换车申请与原/新报价快照已由 `order_change` 与订单事件保留，可回看原单和每次变更。

## D5 车损、违章与租后账务
- `after_rental_case` 表与接口：管理员为已归还或已结算订单登记车损/违章/其他事项（金额、原因、可选证据文件、交接凭证、服务工单），本人与门店/总部可查看；门店/总部可确认模拟扣款或豁免，保留经办人、处理人、处理时间与证据编号。
- 租后扣款单独记账，不改变已结算租金营收；无异常时押金在结算时已按约全额解冻。
- 门店工作台接口 `GET /admin/after-rental-cases?status=` 可按门店与状态筛选。

## 前端
- `OrderDetail.vue` 新增油电读数输入，并挂载 `OrderAfterSalesPanel.vue`：合同查看/打印、自助取还提交（照片上传、里程、油电、停车位、异常说明）、门店待复核通过/转维保/退回、发票申请与处理、租后事项登记与扣款/豁免。
- 时间轴补充 `SELF_CHECKOUT`、`SELF_RETURN_SUBMIT`、`SELF_RETURN_APPROVE`、`SELF_RETURN_REJECT` 等事件标签与错误码提示。

## 验证
- 隔离 MySQL 8.4（`driveflow_test`，Flyway 自动执行 V11），全量后端：**126 项通过，0 失败，0 错误，0 跳过**。
- 新增 `D3D4D5IntegrationTest` 2 项：自助取车→自助还车提交（不释放车辆、不迁移库存、暂停续租/重复提交、退回补件后可重提）→复核通过生成唯一凭证并按提交时刻计费→结算解押；结算后合同生成（含初始版本）、发票申请与开具、车损登记并扣款 200 元、违章豁免，均核对证据/交接/经办人字段。
- 前端 `npm run typecheck`、`npm run lint`、`npm run build` 均通过。

## 说明
- 换车交接的专用凭证记录未额外建表，换车后继续沿用更换车辆后的普通出车/还车凭证；自助取还、发票、租后账务均已覆盖分工验收要点。
- 真实电子发票、真实支付/保险/车锁仍为模拟数据，符合课程约束。
