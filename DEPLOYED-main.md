# DriveFlow 本地部署记录（main@f809256a + 本地修复与续租规则调整）

## 部署版本

- 仓库：<https://github.com/Yu-some/driveflow>
- 分支与提交：`main` / `f809256a1f44a6196962ce1b78924311cfbb2da0`
- 提交时间：2026-12-30 22:05:58 +08:00
- 提交标题：`Merge pull request #99 from Yu-some/feat/admin-store-bookings`
- 本次升级范围：`a10e860d` → `f809256a`，包含分店台账按订单状态汇总、计价规则页整理、账号分页定位修复；不涉及数据库迁移。
- **本地预约热修（未推送远端）**：远程 `main@f809256a` 的 `OrderController.QuoteInput`、`BookingInput` 未声明前端已发送的 `usePoints` 字段，导致 Jackson 拒绝请求并统一返回 `HTTP_400 / 请求格式或参数不正确`。已在本地两个请求 DTO 中补齐 `boolean usePoints` 并传入 `OrderData.Dates` / `OrderData.Booking`；提交预约与试算均可正常接收该字段。
- **本地续租规则调整（未推送远端）**：续租（`EXTEND`）审批通过只更新租期与应付金额，**不再自动补扣**续租差额。用户可在还车前或还车后到收银台主动补款，未补清前不能确认结算；取车前改单（`MODIFY`）仍按原规则即时补退。同步修改了后端、页面提示、业务规则与回归测试。
- 已包含的先前升级：`2908b8ef` → `4a97fcaa` 首页同城可租车型、城市-门店联动和车型图；`4a97fcaa` → `a10e860d` 付款码黑白 SVG 与会话刷新。
- 升级方式：快进到新提交，重建前后端，停止旧实例后用同一数据目录重启；订单、用户、门店、车辆和上传文件保留。

## 当前入口

- 系统地址：<http://127.0.0.1:15185>
- 前端反向代理：`http://127.0.0.1:15185/api/v1/health`
- 后端：`http://127.0.0.1:28182`
- 独立 MySQL：`127.0.0.1:23318`，库名 `driveflow_basic`
- 源码目录：`D:\软件系统开发\driveflow-main`
- 数据与日志目录：`D:\workspace\DriveFlow-Main-2908b8e`（目录名沿用首次部署，升级时不会重置）
- 原有 15184 实例未停止、未修改其数据；新版本使用独立端口、进程与数据目录并行运行。

## 启动与停止

在源码根目录：

```powershell
.\start-main.cmd          # 启动；已运行时请先停止
.\start-main.cmd -Verify  # 只检查前后端健康状态
.\stop-main.cmd           # 停止本部署实例
```

等价 PowerShell 命令：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\deploy\start-main.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\deploy\start-main.ps1 -Verify
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\deploy\stop-main.ps1
```

## 登录账号

- 普通用户：`driver`；另有 `basic001` 至 `basic099`
- 管理员：`admin`
- 密码沿用根目录 `.env` 中的 `DEMO_USER_PASSWORD` / `DEMO_ADMIN_PASSWORD`，不在本文记录明文。
- 演示驾驶资料均为虚构样例。

## 实际验收结果（2026-12-30 22:09）

- 后端：先停止占用 JAR 的旧实例，再执行 `.\mvnw.cmd -B -ntp -DskipTests package`，BUILD SUCCESS，生成 `server/target/driveflow.jar`。
- 前端：`npm.cmd run build`，`vue-tsc --noEmit` 通过，Vite 生产构建成功（2384 个模块）。
- 健康检查：前端代理与后端 `/api/v1/health` 均 HTTP 200、`UP`。
- 预约试算：`driver` 登录后，以门店 2 在售车辆 `181`、`2026-12-30T22:30:00+08:00 → 2027-01-07T10:00:00+08:00`、周租套餐、`usePoints=false` 试算，返回 HTTP 200、应付 `2386.25`（门店 2 当前为 9–24 点）。
- `usePoints=true` 且积分为 0 时返回明确的 `POINTS_NOT_ENOUGH` 业务错误，不再被当作未知字段 400。
- 预约提交 DTO 回归：使用 `usePoints=false` 和故意无效的报价指纹提交 `/orders`，返回 HTTP 409 `PRICE_CHANGED`（说明请求体已成功绑定，随后按业务规则拒绝旧指纹）；订单总数保持 300，没有产生测试订单。
- 营业时间说明：当前数据库仅门店 2（天津南站店）`open_hour=9, close_hour=24`；门店 1、3–30 仍为 9–18 点。门店 1 的 22:30 返回 `OUTSIDE_BUSINESS_HOURS` 属于当前配置的正确业务拦截。
- 数据保留：重启前后均为 300 笔订单、最大订单号 300、102 个账号、30 家门店、100 辆车；Flyway 校验 28 个迁移，Schema 当前 V32 且无需新增迁移。
- 启动日志：后端 `Started DriveFlowApplication` 与 `Basic ready: driveflow_basic` 正常，日志中无 `ERROR` / `Exception`。
- `driver` 登录返回 `USER`，`GET /api/v1/orders?page=1&size=2` 返回 HTTP 200、共 3 笔；`-Verify` 输出 `Release ready: http://127.0.0.1:15185 (main@f809256a + local fixes)`。

### 续租差额延后补款验收（2026-12-30 23:09）

- 后端全量测试：在隔离库 `driveflow_test` 执行 `.\mvnw.cmd -B -ntp test`，**194 项通过，0 失败，0 错误**；包含新增续租回归：审批后应付增加但不产生自动 `SUPPLEMENT`，收银台显示待补款；还车后未补款时结算返回 `BALANCE_UNPAID`，用户补款后才能结算并解押。
- 后端打包：`.\mvnw.cmd -B -ntp -DskipTests verify`，Checkstyle **0 违规**，生成 `server/target/driveflow.jar`。
- 前端：`npm.cmd run build`，类型检查与 Vite 构建通过（2384 个模块）；线上 `OrderChangePanel.vue` 已显示“续租差额不自动扣款、收银台主动补款、结算前必须补齐”的提示。
- 当前历史订单 `302` 在修改前已自动补记 `1,318.16 元`，保持历史入账不回滚；后续新提交并获批的续租请求才按延后补款规则执行。
- 服务健康检查通过，数据保留：302 笔订单、30 家门店、100 辆车；Flyway V32。

## 本地部署叠加说明

干净克隆的 `HEAD` 是远程 `main@f809256a`。为在本机复用演示数据并隔离运行，仅在工作区叠加以下未提交内容，未推送远端：

- 新增 `server/src/main/java/com/driveflow/config/BasicData.java` 与 `server/src/main/resources/basic/stores.sql`：生成 30 店、100 车、100 用户、300 订单的基础演示集。
- 修改 `server/src/main/java/com/driveflow/config/DevelopmentData.java`：为演示账号初始化设置顺序，确保基础数据在其后执行。
- 修改 `server/src/main/java/com/driveflow/modules/order/OrderController.java`：补齐 `QuoteInput`/`BookingInput` 的 `usePoints` 字段并传递，修复“请求格式或参数不正确”导致无法试算/预约。
- 修改 `server/src/main/java/com/driveflow/modules/order/OrderChanges.java`、`OrderPaymentPort.java`：续租差额不自动补记，改单差额补退保持不变。
- 修改 `web/src/components/OrderChangePanel.vue`：续租试算、待审与审批界面明确延后补款规则，并仅在改单时展示模拟补退失败选项。
- 修改 `docs/02-需求规格说明书/业务规则.md`、`docs/05-系统测试报告/测试计划与用例.md` 及续租/结算集成测试断言。
- 修改 `web/src/components/ReturnBooking.vue`：还车预约只有一个可用时段时自动选中，并在未选时段时显示提示，避免“确认费用并提交”因未选时段而保持禁用造成困惑。
- 修改 `server/mvnw.cmd`：沿用本机已验证可执行的 Maven Wrapper。
- 新增 `deploy/start-main.ps1`、`deploy/stop-main.ps1`、`start-main.cmd`、`stop-main.cmd`：独立端口/目录的启动、停止和验收脚本。
- `.env` 为本地配置，已被仓库忽略，不纳入提交。
- 部署脚本注释保持 ASCII，避免 Windows PowerShell 5.1 在无 BOM UTF-8 文件上误解析中文注释。
