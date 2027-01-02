# D · 订单履约贯通（现场执行记录）

按组长《DriveFlow 系统测试补齐分工》里 D 的“订单履约贯通”，用独立账号从报价走到统计，逐步调接口并用库表核对。脚本 `tests/perf/d-fulfillment.mjs`，一次运行一条链路，失败即中断并打印已完成步骤。

> **口径说明。** 本文数据为 2026-12-31 在 `origin/main` 提交 `08734d3` 上、本机隔离环境（`127.0.0.1:28290` + `driveflow_test`，Flyway V32）的复跑结果，取代此前 `127.0.0.1:18249`/V31 的那一轮；订单号、账单号、金额与门店数随新库重新生成，旧记录保留在 git 历史。本轮另一个变化是下单与查询接口统一为 `startAt/endAt` 分时契约，脚本已同步改动。

## 一、环境与夹具

| 项 | 内容 |
| --- | --- |
| 被测版本 | `origin/main` 提交 `08734d37a8d4176e9996d5b48905f3727a5ea58a`（2026-12-31 复跑），本机打包 `driveflow.jar` |
| 服务 | Spring Boot 单实例 `127.0.0.1:28290`，空库 Flyway 迁移到 V32，`/api/v1/health` 返回 `UP` |
| 数据库 | MySQL 8.0.46 隔离库 `driveflow_test`，1,001 台车（1,000 种子 + 夹具 3401）、约 10 万订单 |
| 账号 | 用户 `perfuser200`（下单）、`perfuser201`（占用校验）、门店管理员 `perfadmin1`（取车店 2）、`perfadmin4`（归还店 5）、总部 `admin` |
| 夹具车 | `3401`，初始在店 2、`LISTED`，测试前后都清干净 |

## 二、贯通步骤

| 序 | 环节 | 接口 | 实测结果 |
| --- | --- | --- | --- |
| 1 | 驾驶资格 | `GET /me/driver-license` | `VERIFIED`、`eligibleNow=true`（首次运行时按真实流程补办：上传正副页 → 提交 → 总部审核） |
| 2 | 报价 | `POST /quotes` | 820.00，返回报价指纹 |
| 3 | 下单 | `POST /orders` | `PENDING`，`orderVersion=1` |
| 4 | 审批 | `POST /admin/orders/{id}/decision` | `APPROVED`，`order_event` 落 `APPROVE` 一条 |
| 5 | 通知 | `GET /messages` | 下单人收件箱收到该单通知 1 条 |
| 6 | 首付 | `POST /orders/{id}/payments` | 先 `simulateFailure` 留 1 条失败流水（原因“模拟支付失败”），重试同一笔后 `PAY:SUCCESS:820.00`、押金 `FREEZE` 2,000 + 500（`VEHICLE:FROZEN:2000.00`、`TRAFFIC:FROZEN:500.00`），`netPaid=820.00`、`due=0.00` |
| 7 | 取车 | `POST /admin/orders/{id}/checkout` | 订单 `RENTING`，`handover` 出车 1 条；车辆资产状态仍 `LISTED`（在租由订单占用表达） |
| 8 | 在租占用 | `POST /orders`（另一用户） | `409 VEHICLE_UNAVAILABLE`，同车同窗不得二次售出 |
| 9 | 跨店还车 | `POST /admin/orders/{id}/return`（归还店 5） | `RETURNED`，车落到店 5，入库交接 1 条，`vehicle_transfer` 完成 1 条 |
| 10 | 结算 | `POST /admin/orders/{id}/settle` | `SETTLED`，`billNo=BILL-69bb802d…`，`settlement` 1 条；押金 `FREEZE 2,500` → `RELEASE 2,500` 全额退还（`PAY:SUCCESS:1:820.00`、`RELEASE:SUCCESS:2:2500.00`） |
| 11 | 时间轴 | `GET /orders/{id}/events` | 6 个事件：`SUBMIT → APPROVE → PAYMENT_SUCCESS → CHECKOUT → RETURN → SETTLE` |
| 12 | 时间轴落库 | — | `order_event` 六类各 1 条，与接口返回一致 |
| 13 | 统计 | `GET /admin/network` | 6 家门店（本环境演示门店）；本店/归还店台账含这台车与这笔订单 |
| 14 | 库存守恒 | — | 车队合计 1,001 = 各店库存之和，该车只落在归还店 5 |

## 三、这次运行暴露并已确认的口径

| 现象 | 结论 |
| --- | --- |
| 取车要求已进入租期 | 出车校验当前时刻已到 `start_at` 且未过 `end_at`，否则 `409 INVALID_STATE`；分时单把 `start_at` 前移到当前整点后取车通过 |
| 车辆状态不随出车改写 | 出车后车辆仍是 `LISTED`，占用由 `rental_order` 状态表达，`availability` 据此排除 |
| 付款失败重试不新开流水 | 同一 `businessKey` 重试会原地更新为 `SUCCESS`，重试后 `FAILED` 记录清零 |
| 报价不占库存 | 在租车辆仍可报价，占用在下单环节才拦，错误码 `VEHICLE_UNAVAILABLE` |

## 四、补测：改单续租、自助还车复核、差额补款

第一轮把主链跑通后，按分工把剩下三项补在同一个夹具车上，脚本 `tests/perf/d-fulfillment-extra.mjs`，一次运行 14 步全过。

| 序 | 环节 | 接口 | 实测结果 |
| --- | --- | --- | --- |
| 1 | 分时单取车 | `POST /admin/orders/{id}/checkout` | 订单 `RENTING`，租期 `2026-12-31 01:00 → 2027-01-02 03:00`（库内 UTC 存储） |
| 2 | 续租前订单 | — | 租金 `620.00`，`end_at` 为 `2027-01-02 03:00`，续租目标 `2027-01-03T11:00:00+08:00` |
| 3 | 改单提交与审批 | `POST /orders/{id}/changes`、`POST /admin/orders/{id}/changes/{changeId}/decision` | 提交后 `PENDING`，门店审批 `APPROVED`，差额 `360.00` |
| 4 | 改单续租 | — | `originalPayable 820.00 → proposedPayable 1180.00`，`delta 360.00`；`end_at 2027-01-02 03:00 → 2027-01-03 03:00`，租金 `620.00 → 980.00`，事件补 `EXTEND_SUBMIT`、`EXTEND` |
| 5 | 改单后订单状态 | — | `RENTING`，`orderVersion 1 → 2` |
| 6 | 自助服务开关 | `PATCH /admin/stores/5/self-service` | 归还店 5 `selfReturn=true`、`selfCheckout=false`，`GET /stores/5/self-service` 读到同一状态 |
| 7 | 自助还车提交 | `POST /orders/{id}/self-return` | `PENDING_REVIEW`，里程 `1100`，照片走 `POST /me/files`（scope `HANDOVER`），车不释放 |
| 8 | 待复核列表 | `GET /admin/self-returns` | 归还店 5 看到 1 条，`orderId` 对得上 |
| 9 | 门店复核 | `POST /admin/orders/{id}/self-returns/{submissionId}/decision` | `APPROVED`，订单 `RETURNED`，车落店 5 且回到 `LISTED`，`handover` 入库 1 条 |
| 10 | 逾期还车冻结账单 | `POST /admin/orders/{id}/return` | 账单冻结：租金 `620.00` + 异地费 `200.00` + 逾期 `500.00` |
| 11 | 差额补款 | `POST /orders/{id}/payments`（`kind=BALANCE`） | `netPaid 820.00 → 1,320.00`，`due 0.00` |
| 12 | 补款流水 | — | `SUPPLEMENT:SUCCESS:500.00`，补款后 `due 0.00` |
| 13 | 逾期单结算 | `POST /admin/orders/{id}/settle` | `SETTLED`，应收 1,320.00 = 净付 1,320.00，`balance_amount 0.00` |
| 14 | 门店开关还原 | `PATCH /admin/stores/5/self-service` | 归还店 5 恢复为跑前原值（`selfReturn=true`），不改变共享门店配置 |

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

- `D:\codedrive\drivetmp\perf-d\fulfill-1798684187891\fulfillment.json`：主链 14 步的接口结果与库表核对数字（订单 #1100001、车 3401、店 2 取 / 店 5 还）。
- `D:\codedrive\drivetmp\perf-d\extra-1798684581959\extra.json`：补测 14 步（续租、自助还车、差额补款）的接口结果与库表核对数字。
