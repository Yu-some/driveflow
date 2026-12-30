# P06 双机实测环境（2026-12-30）

本文件记录本轮 5 GHz 热点复测的实际条件。测试结果见 [upload-summary.json](upload-summary.json)，操作与签认要求见 [P06 双机实测操作单](../P06-双机实测操作单.md)。

## 1. 两台独立物理电脑

| 项目 | 电脑 A（服务端） | 电脑 B（独立客户端） |
| --- | --- | --- |
| 主机名 | `LAPTOP-7CU0HLUJ` | `LAPTOP-I64HES37` |
| 局域网 IPv4 / 掩码 | `10.140.185.98/24`（A 端确认） | `10.140.185.61/24` |
| 默认网关 | `10.140.185.187` | `10.140.185.187` |
| 实际联网网卡 | Realtek RTL8852BE WiFi 6 802.11ax PCIe Adapter | Intel(R) Wi-Fi 6E AX211 160MHz |
| 连接方式 | Wi-Fi | Wi-Fi |
| SSID / 频段 | `OPPO Reno12`，5 GHz，信道 157，802.11ac，WPA3 | `OPPO Reno12`，5 GHz，信道 157，802.11ac，WPA3 |
| 协商速率 | 接收/发送均 `866.7 Mbps`（A 端确认） | 测试开始时接收 `702 Mbps`、发送 `780 Mbps`（`upload-summary.json` 记录 `linkSpeedMbps=780`） |
| 测试端口 | `0.0.0.0:18106` | 通过 `WLAN`、源地址 `10.140.185.61` 访问 A |

B 的 `upload-summary.json` 记录：`apiHost=10.140.185.98`、`targetHost=10.140.185.98`、`egressInterface=WLAN`、`egressSourceAddress=10.140.185.61`、`adapter=Intel(R) Wi-Fi 6E AX211 160MHz`、`linkType=Wi-Fi`、`linkSpeedMbps=780`。A 的局域网地址不是 `127.0.0.1`、`localhost`，也不是 B 上的 VMware 虚拟网卡地址（`192.168.154.1`、`192.168.136.1`）。

## 2. A 端隔离环境

以下为 A 端在测试前提供的确认信息：

- 代码版本：最新 `main`，提交 `57da49afeadd66e343f798c551c02936bb0a68cc`（短提交 `57da49a`），后端从干净工作树重新构建并打包进 Java 17 Docker 镜像。
- 全新隔离数据库：`driveflow_perf_p06lanr2`；新 Docker 数据卷 `driveflow_p06lanr2_driveflow_mysql`。测试前 `user_account=2`（仅 `driver`、`admin`）、`file_asset=0`、`rental_order=0`，Flyway 末版为 29。
- 专用文件目录：`D:\Docker\P06LAN\R2\files`（容器内 `/app/data/files`），测试前 0 个条目。
- Docker 容器 `driveflow_p06lanr2-server-1`、`driveflow_p06lanr2-db-1` 运行且健康；`SERVER_ADDRESS=0.0.0.0`、`DEMO_ENABLED=true`，MySQL 只监听 `127.0.0.1:13308`。
- Windows 防火墙只允许 B 的 `10.140.185.61` 访问 TCP 18106，覆盖 Public 配置文件；Docker Desktop 的宽泛入站规则保持禁用。
- A 端本机健康检查和管理员登录通过；B 端测试前对 A 的 `/api/v1/health` 返回 HTTP 200、`code=OK`、`status=UP`。
- A 端在 B 发起本轮测试前重新创建了新的数据卷、隔离库和文件目录；同一天较早的 2.4 GHz 热点失败尝试使用的旧库和旧目录已弃用，不属于本轮结果。

## 3. B 端测试条件

- B 使用 [c-upload.mjs](../../../tests/perf/c-upload.mjs) 的纯 HTTP 模式，只登录管理员并发起上传、回读请求，不读写 MySQL。
- 测试前已退出 `Clash Verge`，系统代理为关闭状态，无其他 VPN/代理进程，也无其他压测或构建负载。
- 两端连接同一 `OPPO Reno12` 5 GHz 热点，处于同一网段 `10.140.185.0/24`；B 已能解析 A 的 ARP 项并通过 `/api/v1/health`。
- 说明：本轮汇总生成时，`network.localAddresses` 条目只写出了地址和掩码（脚本未带出接口名）；实际出口以 `egressInterface=WLAN`、`egressSourceAddress=10.140.185.61` 为准。测试后仅修复了这个元数据字段的接口名展示，未改动上传、回读或计时逻辑。

## 4. 网络口径与待补证据

手机热点属于临时热点网络，**不是有线固定局域网**。本轮结果证明两台独立物理电脑经 Wi-Fi 5 GHz 局域网直连完成了上传和回读，但“固定局域网”是否满足正式验收口径需由评审人确认；报告必须如实记录网络类型，不能写成有线固定局域网。

截至本文件写入时仍需补齐：

- A 端测试后的落库复核：`file_asset` 应新增 30 行（15 个 `VEHICLE`、15 个 `HANDOVER`，字节数均为 5,242,880，上传者为同一管理员），`admin_audit` 应新增 30 条 `FILE_UPLOAD`，专项文件目录应新增 30 个文件；以及 A 端监听/防火墙/版本截图。
- B、D 对回读文件的人工确认，见 [manual-confirmation.md](manual-confirmation.md)。
- 学生人工复核、Issue #1 勾选和正式提交。
