# D · 订单履约贯通（现场执行记录）

按组长《DriveFlow 系统测试补齐分工》里 D 的“订单履约贯通”，用独立账号从报价走到统计，逐步调接口并用库表核对。脚本 `tests/perf/d-fulfillment.mjs`，一次运行一条链路，失败即中断并打印已完成步骤。

## 一、环境与夹具

| 项 | 内容 |
| --- | --- |
| 被测版本 | main `007a23d`（含 PR #81 的 V31 索引、#82、#83），本机打包 `driveflow.jar` |
| 服务 | Spring Boot 单实例 `127.0.0.1:18249`，Flyway 到 v31，健康检查 6 秒就绪 |
| 数据库 | MySQL 8.0 隔离库 `driveflow_test`，1,001 台车、约 10 万订单 |
| 账号 | 用户 `perfuser200`（下单）、`perfuser201`（占用校验）、门店管理员 `perfadmin1`（取车店 2）、`perfadmin4`（归还店 5）、总部 `admin` |
| 夹具车 | `3401`，初始在店 2、`LISTED`，测试前后都清干净 |

## 二、贯通步骤

| 序 | 环节 | 接口 | 实测结果 |
| --- | --- | --- | --- |
| 1 | 驾驶资格 | `GET /me/driver-license` | `VERIFIED`、`eligibleNow=true`（首次运行时按真实流程补办：上传正副页 → 提交 → 总部审核） |
| 2 | 报价 | `POST /quotes` | 800.00，返回报价指纹 |
| 3 | 下单 | `POST /orders` | `PENDING`，`orderVersion=1` |
| 4 | 审批 | `POST /admin/orders/{id}/decision` | `APPROVED`，`order_event` 落 `APPROVE` 一条 |
| 5 | 通知 | `GET /messages` | 下单人收件箱收到该单通知 1 条 |
| 6 | 首付 | `POST /orders/{id}/payments` | 先 `simulateFailure` 留 `FAILED`（原因“模拟支付失败”），重试同一笔后 `PAY:SUCCESS:800.00`、押金 `FREEZE` 2,000 + 500，`netPaid=800.00`、`due=0.00` |
| 7 | 取车 | `POST /admin/orders/{id}/checkout` | 订单 `RENTING`，`handover` 出车 1 条；车辆资产状态仍 `LISTED`（在租由订单占用表达） |
| 8 | 在租占用 | `POST /orders`（另一用户） | `409 VEHICLE_UNAVAILABLE`，同车同窗不得二次售出 |
| 9 | 跨店还车 | `POST /admin/orders/{id}/return`（归还店 5） | `RETURNED`，车落到店 5，入库交接 1 条，`vehicle_transfer` 完成 1 条 |
| 10 | 结算 | `POST /admin/orders/{id}/settle` | `SETTLED`，`billNo=BILL-d6500f68…`，`settlement` 1 条；押金 `FREEZE 2,500` → `RELEASE 2,500` 全额退还 |
| 11 | 时间轴 | `GET /orders/{id}/events` | 6 个事件：`SUBMIT → APPROVE → PAYMENT_SUCCESS → CHECKOUT → RETURN → SETTLE` |
| 12 | 时间轴落库 | — | `order_event` 六类各 1 条，与接口返回一致 |
| 13 | 统计 | `GET /admin/network` | 100 家门店；本店/归还店台账含这台车与这笔订单 |
| 14 | 库存守恒 | — | 车队合计 1,001 = 各店库存之和，该车只落在归还店 5 |

## 三、这次运行暴露并已确认的口径

| 现象 | 结论 |
| --- | --- |
| 取车必须落在订单起始日 | 出车校验 `start_date` 等于当天，否则 `409 INVALID_STATE`；下单用了次日会卡在取车 |
| 车辆状态不随出车改写 | 出车后车辆仍是 `LISTED`，占用由 `rental_order` 状态表达，`availability` 据此排除 |
| 付款失败重试不新开流水 | 同一 `businessKey` 重试会原地更新为 `SUCCESS`，重试后 `FAILED` 记录清零 |
| 报价不占库存 | 在租车辆仍可报价，占用在下单环节才拦，错误码 `VEHICLE_UNAVAILABLE` |

## 四、补测：改单续租、自助还车复核、差额补款

第一轮把主链跑通后，按分工把剩下三项补在同一个夹具车上，脚本 `tests/perf/d-fulfillment-extra.mjs`，一次运行 13 步全过。

| 序 | 环节 | 接口 | 实测结果 |
| --- | --- | --- | --- |
| 1 | 分时单取车 | `POST /admin/orders/{id}/checkout` | 订单 `RENTING`，租期 `2026-12-30 07:00 → 2027-01-01 09:00` |
| 2 | 续租报价 | `POST /orders/{id}/change-quotes`（`kind=EXTEND`） | `originalPayable 820.00 → proposedPayable 1120.00`，`delta 300.00`，指纹取 `proposedQuote.quoteFingerprint` |
| 3 | 续租提交 | `POST /orders/{id}/changes` | `PENDING`，落 `EXTEND_SUBMIT` 一条事件 |
| 4 | 门店审批 | `POST /admin/orders/{id}/changes/{changeId}/decision` | `APPROVED`；审批后 `end_at` 由 `2027-01-01 09:00` 推到 `2027-01-02 09:00`，租金 `620.00 → 920.00`，事件补 `EXTEND`，`orderVersion 1 → 2` |
| 5 | 自助服务开关 | `PATCH /admin/stores/5/self-service` | 总部下放 `self_return=true`，`GET /stores/5/self-service` 读到同一状态 |
| 6 | 自助还车提交 | `POST /orders/{id}/self-return` | `PENDING_REVIEW`，照片走 `POST /me/files`（scope `HANDOVER`），车不释放 |
| 7 | 待复核列表 | `GET /admin/self-returns` | 归还店 5 看到 1 条，`orderId` 对得上 |
| 8 | 门店复核 | `POST /admin/orders/{id}/self-returns/{submissionId}/decision` | `APPROVED`，订单 `RETURNED`，车落店 5 且回到 `LISTED`，`handover` 入库 1 条 |
| 9 | 逾期还车 | `POST /admin/orders/{id}/return` | 约定还车日前移一天后还车，账单冻结：租金 `600.00` + 异地费 `200.00` + 逾期 `300.00` |
| 10 | 差额补款 | `POST /orders/{id}/payments`（`kind=BALANCE`） | `SUPPLEMENT:SUCCESS:300.00`，`netPaid 800.00 → 1,100.00`，`due 0.00` |
| 11 | 逾期单结算 | `POST /admin/orders/{id}/settle` | `SETTLED`，应收 1,100.00 = 净付 1,100.00，`balance_amount 0.00` |

这一轮确认的口径：

| 现象 | 结论 |
| --- | --- |
| 续租提交后状态停在 `PENDING`，用户侧 `confirm` 报 409 | 续租/改单由**取车门店**审批（`/admin/orders/{id}/changes/{changeId}/decision`），`confirm` 只给换车用 |
| 续租报价 200 但取不到指纹 | 指纹在 `proposedQuote.quoteFingerprint`，不是顶层字段 |
| 改单只对分时单生效 | `MODIFY/EXTEND` 只支持 `startAt/endAt` 的分时单，且要求订单已 `RENTING`、当前时刻早于 `end_at` |
| 逾期费不计入首付、只在还车冻结 | 应付 = 租金 + 异地费 + 逾期费，差额由 `BALANCE` 补款收口 |
| 自助还车的照片上传 | 用户侧只能走 `/me/files`（`HANDOVER`/`SERVICE_REQUEST`），用门店账号打 `/files` 会 403 |

仍未覆盖一项，如实记在这里：**损伤赔偿金额目前没有单独入账的接口**，车辆损伤走维保工单（`service_request`），不进 `payable`。所以“赔偿补款”这一项是以逾期费作为差额来源验证 `SUPPLEMENT` 通道的；若后续要给损伤单独计费，需要新接口，不在 D 的改动范围内。

## 五、证据

- `server/target/perf-d/fulfill-1798617219063/fulfillment.json`：主链 14 步的接口结果与库表核对数字。
- `server/target/perf-d/extra-1798620463241/extra.json`：补测 13 步（续租、自助还车、差额补款）的接口结果与库表核对数字。
