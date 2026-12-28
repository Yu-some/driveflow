# M04 本机 JMeter 验收

历史订单容量、混合访问、正常下单、独立审批与重启恢复使用[另一套隔离数据和脚本](历史订单实验.md)。下文保留原空库实验。

[验收数据及截图](../../docs/05-系统测试报告/M04-预约审批验收.md) · [测试计划](../../docs/05-系统测试报告/测试计划与用例.md) · [环境准备](../../deploy/README.md)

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
