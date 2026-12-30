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

## 四、未覆盖与待补

| 项 | 状态 | 原因 |
| --- | --- | --- |
| 改单续租（`EXTEND`） | 未跑 | 需按 `change-quotes → changes → confirm` 三段串起来，本次未纳入 |
| 自助还车复核 | 未跑 | 需门店开启自助服务并走 `self-return → admin 决策` |
| 赔偿补款（`BALANCE` 付款） | 未跑 | 需先有损伤赔偿或逾期费用形成差额 |

这三项接着在同一个夹具车上补，结果追加到本文档。

## 五、证据

`server/target/perf-d/fulfill-1798617219063/fulfillment.json`：包含 14 步的接口结果与库表核对数字。
