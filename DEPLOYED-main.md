# DriveFlow 本地部署记录

## 本次重新部署（2026-12-31，main@08734d3）

- 仓库：<https://github.com/Yu-some/driveflow>
- 分支与提交：`main` / `08734d37a8d4176e9996d5b48905f3727a5ea58a`
- 提交时间：2026-12-30 23:42:18 +08:00
- 提交标题：`Merge pull request #100 from Yu-some/test/b-completion`
- 升级范围：`e81afdc0` → `08734d37` 共 4 个提交，仅新增/调整测试与文档（`TimedSettlementIntegrationTest`、`StoreBoardIntegrationTest`、`tests/perf/t19-ui-current.mjs` 及测试报告）；`server/src/main` 与 `web/src` 无差异，无新增数据库迁移。
- 构建：
  - 后端：`server` 目录执行 `.\mvnw.cmd -B -ntp -DskipTests package`，BUILD SUCCESS，生成 `server/target/driveflow.jar`。
  - 前端：`vue-tsc --noEmit` 通过。默认 `npm run build` 在本机因 esbuild 0.28.2 处理大 chunk 时删除临时文件报 `Access is denied` 失败（仅大输入可复现），改用 `node node_modules/vite/bin/vite.js build --target esnext --minify false` 构建通过（2384 个模块，`✓ built`）。运行入口是 Vite 开发服务器，不读取 `dist`，不影响系统运行。
- 启动：执行 `deploy/start-main.ps1`，复用原端口（UI `15185`、API `28182`、MySQL `23318`）和原数据目录 `D:\workspace\DriveFlow-Main-2908b8e`；脚本启动的 MySQL、后端、前端进程已确认独立存活。
- 实际验收（2026-12-31 03:18–03:24）：
  - 直连后端 `http://127.0.0.1:28182/api/v1/health` 与经前端代理 `http://127.0.0.1:15185/api/v1/health` 均 HTTP 200、`UP`；首页与 `/login` HTTP 200，`/src/main.ts` 正常返回编译后的模块。
  - `driver` 登录成功（`USER`），`/me` 返回 `driver`，`/orders?page=1&size=2` 返回 200、共 5 笔；`admin` 登录成功（`ADMIN`），`/admin/health` 返回 `UP`。
  - 数据保留：302 笔订单、102 个账号、30 家门店、100 辆车、200 条 `file_asset` 记录，磁盘 `files` 目录 200 个文件；Flyway 28 个迁移全部成功，Schema V32；启动日志无 `ERROR` / `Exception`。
- 部署脚本 `deploy/start-main.ps1` 的版本输出改为从 `git rev-parse --short HEAD` 动态读取，不再硬编码 `f809256a`。
- 访问地址：<http://127.0.0.1:15185>；启动、停止、检查命令与下文一致（`.\start-main.cmd`、`.\stop-main.cmd`、`.\start-main.cmd -Verify`）。

### 前端断线修复（2026-12-31 03:29）

- 现象：03:28 前后 15185 停止监听，后端 28182 与 MySQL 23318 仍正常，导致页面无法打开。
- 原因：Vite 7 在非 CI 模式下监听 `process.stdin` 的 `end` 事件并据此退出；启动脚本外层进程结束后，前端随之退出。
- 处理：用 WMI `Win32_Process.Create` 以独立进程重新启动 Vite（`API_TARGET=http://127.0.0.1:28182`，写入新 `ui.pid`），并在 `deploy/start-main.ps1` 启动 Vite 前设置 `CI=true` 后立即移除，避免以后因终端/管道关闭而退出。
- 验证：15185 重新监听（node PID 42212），经代理的 `/api/v1/health` 返回 200 `UP`，首页 200，`driver` 经代理登录成功。

### 手机号账号改造（2026-12-31）

- 需求：普通用户注册、登录的账号改用手机号。
- 后端：`AccountService.register` 强制账号为 11 位中国大陆手机号（`1[3-9]\d{9}`），`username` 与 `phone` 同时写入该手机号；非法号码返回 400 `INVALID_ACCOUNT_PHONE`，重复手机号返回 409 `USERNAME_TAKEN`。登录仍按 `username` 查找，因此新账号可直接用手机号登录；存量账号（`driver`、`admin`、`basic*` 等）和接口字段不变，无需数据库迁移。
- 前端：注册页“账号”改为“手机号”输入框（11 位、数字键盘、手机号格式校验）；登录页改为“手机号 / 账号”（普通用户输入手机号，管理员仍可输入账号）；后台账号管理筛选提示同步为“手机号 / 用户名”。
- 文档：功能清单、需求规格说明书、数据字典同步说明新注册手机号规则。
- 验证：
  - `AccountIntegrationTest`（`driveflow_test` 隔离库，`RUN_MYSQL_TESTS=true`）：Tests run 2，Failures 0，Errors 0；覆盖非法手机号 `INVALID_ACCOUNT_PHONE`、重复手机号 `409 USERNAME_TAKEN`、注册后 `username`/`phone` 均为手机号、手机号登录，以及管理员按手机号查询/维护/停用账号。
  - `vue-tsc --noEmit` 通过；后端 `mvnw -B -ntp -DskipTests verify` BUILD SUCCESS、Checkstyle 0 违规；前端 `vite build --target esnext --minify false` 通过（2384 个模块）。
  - 重启后接口实测：`driver`、`admin` 原账号登录成功；`1380000` 注册返回 400 `INVALID_ACCOUNT_PHONE`；新手机号注册返回 `username` 与 `phone` 均为该手机号，手机号登录和 `/me` 成功；重复注册返回 409 `USERNAME_TAKEN`；验证用临时账号已删除，账号总数仍为 102。

### 租后赔偿补款改走模拟收银台二维码（2026-12-31）

- 需求：租后车损/违章的“待补款”原先由用户点一次“模拟支付剩余金额”直接写入成功流水；改为与首付/补款一致的付款方式。
- 后端：`PaymentService` 新增 `CASE` 付款类型。`POST /orders/{id}/payment-sessions` 支持 `{kind:'CASE', channel, caseId}`，金额取服务端该租后事项 `outstanding`，生成 10 分钟有效的模拟二维码会话；`POST /orders/{id}/payments` 需 `kind='CASE'`、`caseId`、`paymentSessionId`、`channel`，校验本人、会话状态/过期/金额/渠道/事项绑定后写入带渠道的 `CASE_PAY` 流水并置事项为 `PAID`，同一 business_key 幂等。`OrderDocuments.respond` 的旧 `PAY` 一键入口改为返回 409 `PAY_VIA_CASHIER`。
- 数据库：新增 Flyway `V33__case_payment_sessions.sql`：`payment_session.kind` 增加 `CASE`，新增 `case_id` 外键指向 `after_rental_case`。
- 前端：`OrderAfterSalesPanel.vue` 的待补款区改为选择微信/支付宝/云闪付 → 生成模拟付款二维码（`PaymentQr`、10 分钟倒计时、刷新）→ 模拟扫码支付成功，成功后刷新事项状态；`api/payment.ts` 扩展 `CASE` 类型与 `caseId`。
- 文档：业务规则、接口清单、数据字典同步说明。
- 验证：
  - `D3D4D5IntegrationTest`（6 项）与 `TimedSettlementIntegrationTest`（27 项）33/33 通过；`DModuleIntegrationTest` 与 `MultistoreAccessIntegrationTest` 44/44 通过（`driveflow_test`，已应用 V33）。
  - `vue-tsc --noEmit` 通过；前端构建通过（2384 个模块）；后端 `mvnw -B -ntp -DskipTests verify` BUILD SUCCESS，Checkstyle 0 违规。
  - 重启后 Flyway 29 个迁移全部成功（Schema V33），`payment_session.case_id` 与外键存在；`driver` 登录正常；对已结算事项 303/#1 调旧一键 PAY 返回 409 `PAY_VIA_CASHIER`，对已 PAID 事项创建 CASE 会话返回 409 `INVALID_STATE`（无数据改动）；前端模块已含“生成模拟付款二维码 / 模拟扫码支付成功”，旧“模拟支付剩余金额”已移除；启动日志无 `ERROR`。

### 开放同一局域网访问（2026-12-31 08:35）

- 把 `deploy/start-main.ps1` 里 Vite 的 `--host` 从 `127.0.0.1` 改为 `0.0.0.0`，重启后监听 `0.0.0.0:15185`；后端 28182 与 MySQL 23318 仍只监听 `127.0.0.1`，局域网请求经 Vite 代理 `/api` 访问后端。
- 本机 WLAN IP 为 `10.111.121.11`；用该 IP 访问首页、`/login`、`/api/v1/health` 均 200，`driver` 登录成功；`127.0.0.1:15185` 仍正常。Windows 防火墙三个配置文件均为关闭状态，无需额外放行。
- 同一局域网设备访问：`http://10.111.121.11:15185`（DHCP 地址可能变化）。公网仍不可直接访问；需要时把 `--host` 改回 `127.0.0.1` 并重启即可恢复仅本机访问。

## 历史部署：main@f809256a + 本地修复与续租规则调整

### 部署版本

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
