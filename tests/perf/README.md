# M04 本机 JMeter 验收

历史订单容量、混合访问、正常下单、独立审批与重启恢复使用[另一套隔离数据和脚本](历史订单实验.md)。下文保留原空库实验。

[验收数据及截图](../../docs/05-系统测试报告/M04-预约审批验收.md) · [测试计划](../../docs/05-系统测试报告/测试计划与用例.md) · [环境准备](../../deploy/README.md)

## 多门店事务与专项实验

在隔离 MySQL 上执行 `RUN_MYSQL_TESTS=true`、`mvn -B verify`。`OrderIntegrationTest` 核对同车抢订、审批与过期，`DModuleIntegrationTest` 从订单、车辆、流转、凭证和收款表核对 P09 的同车竞争、重复请求及故障回滚。集成测试使用专用 `driveflow_test`。

P08、P10 使用另一个启用演示数据的 `driveflow_perf_a`。按[历史订单实验](历史订单实验.md)设置 `DB_NAME`、数据库和演示账号环境变量。P08 与 P10 在同一台机器上串行执行。

```sh
node tests/perf/multistore.mjs seed
node tests/perf/multistore.mjs p08
node tests/perf/multistore.mjs p10
```

`seed` 生成 100 家门店、1,000 辆车、100,000 笔历史还车预约和 202 张独立在租单。P08 同步放行 200 个实际登录会话竞争最后一位，逐轮核对响应、占位和事件。普通提交、改约、撤销、通过和拒绝分别预热 30 秒、采样 120 秒，做 3 轮。P10 运行 100 个分角色会话并采样 30 分钟，按分钟记录资源和锁等待，结束后核对门店覆盖、重新登录、库存及占位。加 `--smoke` 可做短轮预演。汇总和逐请求耗时保存在忽略目录 `server/target/perf`。

P08 中断后，在同一应用版本、隔离快照、连接池和数据库配置上可以指定 `--from-round=1 --from-case=approve`，从首轮审批阶段继续。保留此前已经完整采样且落库通过的阶段报告。客户端超时仍计入原样本错误率，后续轮次准备前从订单详情重新读取预约状态。

NFR43 使用同一隔离 MySQL 实例中的两个空库 `driveflow_restore_source_a` 和 `driveflow_restore_a`。数据库账号需有这两个测试库的建表和读写权限。指定 `MYSQL`、`MYSQLDUMP`、`DB_PORT`、`DB_USER`、`DB_PASSWORD`、`JWT_SECRET`、两个演示密码和 `JAVA`，提前打包后端，从仓库根目录运行以下命令。

```sh
node tests/perf/paired-recovery.mjs
```

脚本只启动并停止这次演练的两个本机应用进程，默认端口 18189 与 18190。先经真实 API 创建待办、结算和上传凭证，再停源应用，将数据库和文件配对备份。计时从导入开始，到恢复后成功登录、打开原待办并回读照片结束。备份、日志和脱敏报告保存在 `server/target/perf`，两库及文件目录保留供复核。再次演练前准备两个空库。

## P01 优化前后复跑

针对 [PR #22](https://github.com/Yu-some/driveflow/pull/22)，分别打包 `cd18c21` 和 `55c3233`，在同一机器、同一份单店最大档快照上逐个启动测量，保持应用配置、日期、客户端和并发档位一致。脚本从本分支执行，通过 `PERF_PORT` 指向被测应用。每版从同一快照开始，`PERF_OUT` 指向不同报告目录。

```sh
node tests/perf/capacity.mjs P01
node tests/perf/writes.mjs book 50 1
```

第一条逐项测车辆检索、日历、试算和本人订单，每档三轮。第二条单独测正常下单，执行 50、100 并发，各三轮，末尾按响应编号逐笔核对订单、事件及待办。每个下单轮次前恢复同一快照并使用对应档位和轮次参数。两版按相同的接口、档位、轮次对齐平均耗时、P90、TPS、技术错误率及业务核对。

## 准备

1. 使用 JDK 21、Node 22.12+、MySQL 8.4 客户端、Apache JMeter 5.6.3。设置 `JAVA_HOME`、`JMETER_HOME`，如果 mysql 不在 PATH，把 `MYSQL` 指向客户端可执行文件。
2. 在本机临时 MySQL 实例新建空库 `driveflow_perf`，将该库授权给项目测试账号。按照部署文档生成根目录 .env。另开终端设 `DB_HOST=127.0.0.1`、`DB_PORT=15307`（按本机调整）、`DB_NAME=driveflow_perf`、`SERVER_PORT=18103`、`DEMO_ENABLED=true`，从 server 目录运行已打包的 JAR。等 Flyway、Flowable 和演示数据初始化成功。
3. 测试终端使用相同 DB_PORT，API 端口不是 18103 时设置 `PERF_PORT`。脚本从 .env 读取数据库与演示登录凭据。默认结果保存在忽略目录 server/target/perf，可将 `PERF_OUT` 指向私有工作目录。禁止使用生产数据或公网服务。

## 顺序执行

在仓库根目录运行以下命令，先完成查询再写入。运行器仅访问 127.0.0.1。

```sh
node --env-file=.env tests/perf/run.mjs check
node --env-file=.env tests/perf/run.mjs queries
node --env-file=.env tests/perf/run.mjs consistency
node tests/perf/dashboard.mjs <上一步打印的结果目录>
```

- `queries.jmx` 用演示用户查询 SUV、101 号车日历、七日试算和本人订单。每名虚拟用户依次循环，每次请求前暂停 250 ms。100、50 线程各三轮，运行 151 秒，按样本开始时间仅统计第 30 秒起的 120 秒。单独补跑一轮可在 queries 后加 `50-3`。若使用第二个全新基线库，指定 `PERF_DB=driveflow_perf_baseline` 并确认服务连到同一个库。查询前后均核对零订单。
- `consistency.jmx` 使用同步定时器，50、100、200 并发分别做抢车、同键重放和抢审批。脚本复制演示账号的测试密码散列，创建 200 个租客和 200 个管理员，通过真实登录取短期令牌。每档复制 101 号车两次。抢车使用 N 人 N 键，重放使用一人一键，审批使用 N 名管理员处理同一抢车成功单。新一轮使用新车辆和账号。
- Groovy 后处理器要求成功响应中的订单 ID 一致。仅抢车的 VEHICLE_UNAVAILABLE 和审批的 INVALID_STATE 可作为预期 409。脚本再检查返回数、成功数及数据库的订单、待办、事件和消息，任一不符即失败。核对 SQL 见 [run.mjs](run.mjs) 中的 verify。
- [summary.mjs](summary.mjs) 计算平均值、P90（向上取整的秩）、TPS、失败率，单列预期冲突、5xx 和超时。同步组 TPS 按第一条开始至最后一条结束计算。原生聚合页位于 dashboard/index.html，包含跨轮间隔，TPS 口径与同步组不同。
- 保留本机原始数据以便复查。临时 input.tsv 含登录令牌，运行器在退出 JMeter 后删除。异常中断请检查该文件。不要提交凭据、日志、TSV、JTL 或完整仪表盘。测试后按本机约定回收临时实例。

## 浏览器联调

用另一套空演示库启动服务。前端在 web 下运行 npm run build，设置 API_TARGET 指向此服务，运行 npm run preview -- --host 127.0.0.1 --port 15178。准备本机 Chrome，确保 Node 可加载 Playwright（可用独立工具目录及 NODE_PATH）。在仓库根目录运行以下命令。

```sh
node --env-file=.env tests/acceptance/approval.cjs
```

该脚本从明天起创建四笔相邻七日订单。重新运行需使用全新演示库或用 START_DAY 指定未占用的起始日偏移量。UI_PORT 默认 15178，截图默认保存到 server/target/shots。计时从管理员点击确认前开始，到用户站内消息可见为止。断线用例从恢复网络开始计时，最后再等一次轮询核对去重。

## C 线：容量、登录、持续运行与图片上传

[Issue #1](https://github.com/Yu-some/driveflow/issues/1) · [性能验收计划](../../docs/05-系统测试报告/测试计划与用例.md#性能验收计划) · [C 线性能验收记录](../../docs/05-系统测试报告/C-账号文件消息性能验收.md)

以下脚本对应新增 NFR09、NFR19、NFR23、NFR25 与 P06。`c-login.mjs`、`c-stability.mjs`、`c-session-pool.mjs` 访问隔离库和本机服务；P06 的 `c-upload.mjs` 已改为在独立电脑 B 上纯 HTTP 运行，不再连接 MySQL，步骤见[双机 P06 图片上传](#双机-p06-图片上传)。本机脚本先准备一个全新的 `driveflow_perf` 数据库，按[部署说明](../../deploy/README.md)配置数据库与 `JWT_SECRET`，再以 `DEMO_ENABLED=true` 启动后端，设置虚构的 `DEMO_USER_PASSWORD`、`DEMO_ADMIN_PASSWORD`（至少 12 个字符），并把 `FILE_STORAGE_DIR` 指向独立目录。测试终端设置同一组 `DB_*`、`PERF_DB=driveflow_perf`、`PERF_PORT`（示例使用 18103）、`MYSQL`（mysql 客户端路径）以及这两个演示口令。脚本默认输出到被忽略的 `server/target/perf-c/<名称>-<时间>/`。

### 复用 A 组正式历史快照（推荐）

A 在最新 `origin/main` 提供 [lab.mjs](lab.mjs)、[history.sql](history.sql) 与[历史订单实验复现](历史订单实验.md)，其中 `lab.seed(100000)` 生成 10,000 普通用户（`perfuser0…`）、1,000 辆车、100,000 笔历史订单及对应事件/交接/入账，并有 1 笔真实预约。C 的脚本已兼容该命名与数据形状；在 A 的 `driveflow_perf_a`（默认 `PERF_PORT=18239`）上复用时，**不要运行 `c-seed.mjs` 或 `c-local-snapshot.mjs`**，只设置：

```powershell
$env:PERF_DB='driveflow_perf_a'
$env:PERF_PORT='18239'
$env:PERF_USER_PREFIX='perfuser'
# 同一组 DB_* / DB_PASSWORD / DEMO_USER_PASSWORD / DEMO_ADMIN_PASSWORD / MYSQL 环境变量
node tests/perf/c-login.mjs
$env:PERF_REQUIRE_NONEMPTY_ORDERS='true'
node tests/perf/c-stability.mjs
Remove-Item Env:PERF_REQUIRE_NONEMPTY_ORDERS
```

`c-login.mjs`/`c-stability.mjs` 会从 `user_account` 读取所有匹配 `^${PERF_USER_PREFIX}[0-9]+$` 的有效普通账号。若从空演示库只准备 C 测试数据，可执行 `node --input-type=module -e "import {seed} from './tests/perf/lab.mjs'; await seed(100000)"`（需 A 脚本要求的 `DB_NAME=driveflow_perf_a` 等环境）；若同时要 A 的 P03/P04 正式数据，按[历史订单实验](历史订单实验.md)运行 `capacity.mjs`。C 已在本机按 A 的 `lab.seed(100000)` 重建正式形状快照，并在干净 `driveflow_perf_a` 上用上述命令完成正式 `c-login.mjs` 三轮（P90 624.847/631.897/636.767 ms，0 错误）和 `c-stability.mjs` 默认 50 并发 30 分钟（336,534 请求全部成功、0% 技术错误、无重启）；脱敏汇总归档为 `a-official-login-summary.json`、`a-official-stability-summary.json`，详见 [C 线性能验收报告](../../docs/05-系统测试报告/C-账号文件消息性能验收.md)。正式 P06 的 `c-upload.mjs` 不读写这些快照，独立在电脑 B 通过 HTTP 执行。

从仓库根目录按顺序运行（默认均采用正式压力口径；跑前不要同时做测试/构建，以免污染耗时）：

```sh
node tests/perf/c-seed.mjs
# 可选：仅用于 C 的本地 P04 预演，生成 1,000 辆车与 100,000 笔 SETTLED 历史订单；
# 不是 A/B 的正式 P03 容量种子。正式实验应换用团队统一最大档快照。
node tests/perf/c-local-snapshot.mjs
node tests/perf/c-login.mjs
node tests/perf/c-stability.mjs
```

- `c-seed.mjs`：默认写入 10,000 个 `perf00000`… 的虚构 ACTIVE/USER 账号，复用 `driver` 的测试密码摘要；不输出明文口令或令牌。核对总行数、ACTIVE/USER 行数、唯一用户名、复制摘要行数与 ID 范围，结果写 `seed-summary.json`。`PERF_USERS` 可调整规模。
- `c-login.mjs`：默认 50 个并发请求独立账号，预热 30 秒、采样 120 秒、重复 3 轮。每轮轮转 10,000 个账号，逐响应核对 HTTP 200、`code=OK`、用户 ID/用户名/角色/状态与请求账号一致、无 `passwordHash`/`tokenVersion`/`phone`，并解码 JWT 核对 `sub`、`version` 与有效期；不保存令牌。输出每轮 `round-N.json`、只含耗时/状态/账号索引的 `round-N-samples.jsonl` 及 `login-summary.json`。判定：无技术错误或异常响应、P90 ≤ 1,000 ms。快速预演可设 `PERF_CLIENTS=10 PERF_WARM_SEC=2 PERF_SAMPLE_SEC=6 PERF_ROUNDS=1`，正式记录不得使用预演数据。
- `c-session-pool.mjs`（P08/P10 复用）：从隔离库选择 `role='USER' AND status='ACTIVE' AND store_id IS NULL` 且匹配 `^${PERF_USER_PREFIX}[0-9]+$` 的账号，默认 `PERF_SESSION_USERS=200`、`PERF_SESSION_CONCURRENCY=20`。每人仅登录一次，核对 HTTP 200/OK、用户名、USER 角色、JWT `sub` 与账号一致，并断言用户 ID 与令牌哈希均唯一；再用各自令牌 GET `/orders?size=1&page=1`，要求全部 200/OK，输出脱敏的 `session-pool-summary.json`。原始令牌只保存在进程内存，不写磁盘或日志。A 的 `driveflow_perf_a` 设置 `PERF_USER_PREFIX=perfuser` 后运行；P10 的混合角色脚本可从 `c-common.mjs` 导入 `openIndependentSessions([{username,password,expectedRole,expectedStoreId}...])` 取得每人独立令牌并复用。该脚本只验证会话池可用，不代替 P08/P10 的业务、占位或库存压测。
- `c-stability.mjs`：默认 50 个不同普通账号、持续 1,800 秒；每人按顺序读取带日期筛选的车辆列表、30 天日历、七日试算、本人订单，每次请求前等待 250 ms。逐响应核对字段、日历 30 天、试算七日明细和本人订单总数与数据库快照一致。默认在还剩 360 秒时把 50 个用户分 5 批、每批间隔 10 秒重新登录，认证耗时单独记录。每 5 秒读取管理员监测接口，保存 `monitor.ndjson`、`requests.ndjson` 与 `stability-summary.json`。判定：无技术/非预期错误、技术错误率 <1%、进程 PID 不变且 uptime 连续增长（无崩溃/重启）、认证和监测成功且持续时长满足。快速预演可用 `PERF_STABILITY_CLIENTS=10 PERF_STABILITY_SEC=45 PERF_REFRESH_LEAD_SEC=30 PERF_REFRESH_GAP_SEC=1 PERF_MONITOR_SEC=2`；正式验收必须用默认 30 分钟。
- `c-upload.mjs`：电脑 B 的纯 HTTP P06 客户端，不读写 MySQL。默认 30 个各 5,242,880 字节的有效文件（PNG/JPEG 交替，前 15 个车辆图、后 15 个交接凭证），一个总部管理员逐个上传并计时；随后匿名回读全部车辆图、总部管理员按授权回读全部交接照片，分别核对 MIME、字节数、SHA-256 并单列耗时，另抽查匿名读交接照为 401。输出 `upload-summary.json`，并把回读结果另存到 `readback/` 供 B、D 人工核对。判定 P90 ≤ 3,000 ms、30 个全成功且回读全部一致。快速预演可用 `PERF_UPLOAD_FILES=4`；只有 `P06_FORMAL=false` 才允许本机或回环自检，该结果不得作为正式 P06 证据。
- `c-local-snapshot.mjs`：仅在 C 本地预演时补齐最大档读取面（1,000 辆车，其中 999 辆上架；100,000 笔已结算历史订单分配给 10,000 个用户，每人 10 笔），只删除并重建 `order_no LIKE 'PF%'` 的演练订单。正式 P04 的 100 并发组合及 P01/P02/P03 仍由 A/B/D 的牵头脚本与统一快照记录；C 的报告应注明两种数据的来源区别。

`GET /api/v1/admin/monitor` 是 C 新增的管理员稳定性监测快照：返回 PID、启动时刻、uptime、可用 CPU 数、进程/系统 CPU、JVM 堆与非堆内存、线程数和 Hikari 连接池 active/idle/total/awaiting/max。匿名 401、普通用户 403；不返回数据库 URL、凭据、线程栈或请求内容。它只用于采样，不代替业务健康检查或正式 APM。

原始 `*.jsonl` 只留在本机 `server/target/perf-c` 供复查，不提交；凭证、令牌和数据库口令不得写入测试结果或 Issue。当前仓库中保存的是汇总表、环境、数据规模、判定和脱敏证据，见 [C 线性能验收记录](../../docs/05-系统测试报告/C-账号文件消息性能验收.md)。

### 双机 P06 图片上传

正式 P06 需要两台真正独立的物理电脑：电脑 A 运行后端与 MySQL，电脑 B 只运行下列脚本并发起全部上传、回读 HTTP 请求。同一宿主机上的虚拟机、WSL、容器或不同网卡不能充当第二台电脑。完整操作与签认要求见 [P06 双机实测操作单](../../docs/05-系统测试报告/P06-双机实测操作单.md)。

电脑 A 由另一名同学准备：与 B 接入同一固定局域网且位于同一网段，关闭 VPN、代理和 AP 隔离；使用全新的隔离库、空的专用 `FILE_STORAGE_DIR` 和虚构口令，设置 `SERVER_ADDRESS=0.0.0.0`。Windows 防火墙只允许电脑 B 的当前 IP 访问测试端口，并留存 A 端主机名、IP、真实网卡、连接方式、带宽和监听地址。B 不连接 A 的 MySQL，因此无需 SSH 隧道或开放 MySQL 端口。

电脑 B 在 PowerShell 中设置下列变量后运行。网卡、连接方式和带宽必须从 B 的实际系统读取；使用 Wi-Fi 就如实写 Wi-Fi，不得写成有线。`PERF_LINK_NOTE` 同时写清 A、B 两端信息和“同局域网、关闭 VPN/代理/AP 隔离”的人工确认。

```powershell
$env:PERF_HOST='<电脑 A 的局域网 IPv4>'
$env:PERF_PORT='18106'
$env:PERF_ADMIN_USERNAME='admin'
$env:PERF_ADMIN_PASSWORD='<电脑 A 设置的虚构管理员口令>'
$env:PERF_ADAPTER='<B 端实际网卡名称>'
$env:PERF_LINK_TYPE='<Wi-Fi 或 Ethernet>'
$env:PERF_LINK_SPEED_MBPS='<B 端实际协商带宽>'
$env:PERF_LINK_NOTE='B=<主机名/IP/网卡/连接方式/带宽>; A=<主机名/IP/网卡/连接方式/带宽>; 两端同局域网，关闭 VPN、代理和 AP 隔离'
node tests/perf/c-upload.mjs
```

默认按正式模式运行：`PERF_HOST` 必须是局域网私有 IPv4，不能是 `127.0.0.1`、`localhost`、VPN/公网地址或 B 自己的地址，并且必须与 B 的某个实际 IPv4 网卡处于同一网段；缺少网卡、连接方式、带宽或连接说明会直接失败。脚本运行前关闭 B 上的其他压测和构建负载。结果目录会打印在终端；`upload-summary.json` 中应看到 `passed: true`、`acceptance.formalP06: true`、`network.apiHost` 为 A 的局域网 IPv4。最后还需 B、D 分别核对 `readback/` 中的车图与交接照片并人工签认，只有两台独立物理机确实经局域网发起请求时，才能作为正式 P06 证据。

已有结果可用 `node tests/perf/verify-p06-evidence.mjs <upload-summary.json> <readback目录> [回读清单.json] [输出报告.json]` 做程序一致性复核：重算上传/回读统计，核对回读文件数量、字节数、SHA-256 和清单。该工具只作 AI/程序复核，不产生或替代 B、D 的人工确认。

## B 组 P07/P08 收尾：NFR29 / NFR37 / NFR39

`b-multistore-gaps.mjs` 在 A 的百店共享快照上补齐还车余位（NFR29）、门店与总部经营统计（NFR37），并核对 10 万条历史还车预约（NFR39）。P09（跨店验收入库、人工调度）由 D 的验收报告覆盖，不在本脚本范围。它复用 `multistore.mjs seed` 生成的 100 家门店、1,000 辆车、100,000 笔历史租赁、100,000 笔历史还车预约与 202 张在租订单；不使用 A 的 `p08`/`p10` 结果代替独立负载。

环境与 A 的正式 P08/P10 对齐：MySQL 8.4 独立实例（`innodb_buffer_pool_size=2 GiB`、`innodb_redo_log_capacity=1 GiB`、`innodb_flush_log_at_trx_commit=1`），应用 `-Xmx1536m` 并设置 `--spring.datasource.hikari.maximum-pool-size=20`，`DEMO_ENABLED=true`。在隔离库空库首次启动应用后先执行 `node tests/perf/multistore.mjs seed`。

脚本通过 `mysql2` 连接隔离库做前置恢复和落库核对，需将其路径通过 `MYSQL2_MODULE` 指向 `mysql2/promise.js`（可在独立临时目录 `npm install mysql2`，不要把临时依赖提交仓库）。同时设置 `DB_HOST/DB_PORT/DB_NAME=driveflow_perf_a/DB_USER/DB_PASSWORD`、`DEMO_USER_PASSWORD`、`DEMO_ADMIN_PASSWORD`、`MYSQL`、`PERF_PORT=18239`、`PERF_OUT`。

```powershell
node tests/perf/b-multistore-gaps.mjs nfr39
node tests/perf/b-multistore-gaps.mjs nfr29
node tests/perf/b-multistore-gaps.mjs nfr37 --allow-fail
```

- 默认与 P07/P08 口径一致：100 并发、预热 30 秒、采样 120 秒、重复 3 轮；`--smoke` 只做 1 秒预热、4 秒采样、1 轮，不能作为验收数据。`--allow-fail` 仅在需要完整记录未达标轮次时使用，仍会把技术错误或业务错误判为失败。
- `nfr29` 的功能核对与压测使用不同订单：功能核对验证容量 3、待审+已通过各 1 时第三人余 1、本人排除自己的占位、其他日期独立、满额 409 和容量 0 的暂停时段；压测使用前 100 张 MSA 在租订单。
- `nfr37` 的 50 个门店账号只看到本店，50 个总部账号看到 100 店，并逐轮对照数据库台账。优化前门店端通过、总部端未达标；PR #72 优化（同一营业小时共享总部查询）后，A 的正式复测与本组独立复测均三轮通过，独立复测见 [B-P07-P08 性能收尾复测](../../docs/05-系统测试报告/B-P07-P08-性能收尾复测.md)。
- 测试结果保存到 `PERF_OUT/accept-*`，原始样本含账号/令牌，禁止提交仓库。

## T21 自助还车同一申请并发复核

`t21-self-return-review-race.mjs` 专门验证“两个不同管理员用不同幂等键同时通过同一份自助还车申请，只生成一套归还凭证”的正确性，不是吞吐压测。只允许新建的隔离库 `driveflow_t21_race` 或 `driveflow_test`；脚本会写入虚构驾照、复核管理员、车辆和订单，并在结束后还原门店自助开关。被测 JAR 必须来自含本轮测试的 main，使用 `DEMO_ENABLED=true` 和虚构演示口令启动，并让应用与脚本指向同一个 `DB_NAME` 和端口。另设置 `MYSQL` 客户端、`DB_*`、`DEMO_USER_PASSWORD`、`DEMO_ADMIN_PASSWORD`、`PERF_PORT` 和自定义 `T21_OUT`，在仓库根目录运行：

```powershell
node tests/perf/t21-self-return-review-race.mjs
```

脚本按真实 HTTP 完成报价、下单、审批、首付、出车和自助还车提交，再同步发起两个复核请求并回查 MySQL。每轮要求恰好 `200 OK` 与 `409 INVALID_STATE` 各一个，`OUT`/`IN` 交接、批准事件、用户通知、冻结账单各 1 条，结算、流转及失败请求的幂等记录为 0。结果在 `T21_OUT/summary.json`，原始令牌和口令不会写入结果。2026-12-31 的三轮记录见 [T21 自助还车并发复核补测](../../docs/05-系统测试报告/T21-自助还车并发复核补测-20261231.md)。
