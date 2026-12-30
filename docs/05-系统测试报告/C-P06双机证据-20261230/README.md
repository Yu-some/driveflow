# P06 双机验收 A 侧证据（5 GHz 手机热点，2026-12-30）

[Issue #1](https://github.com/Yu-some/driveflow/issues/1) · [C 线性能验收](../C-账号文件消息性能验收.md) · [性能脚本说明](../../../tests/perf/README.md)

本页归档第二轮 P06 双机技术实测后，在 A 侧（服务端）做的只读核对。测试通过手机热点 `OPPO Reno12` 的 5 GHz 频段进行：A 为 `10.140.185.98/24`，B 为 `10.140.185.61/24`；连接为 Wi-Fi、信道 157、802.11ac，A 的接收和发送协商速率均为 866.7 Mbps。B 从独立客户端发起上传；本页记录的是 A 侧环境、接口和落库事实。

## 隔离环境

- 主机：`LAPTOP-7CU0HLUJ`，Windows 11；真实网卡为 `WLAN` / Realtek RTL8852BE WiFi 6 802.11ax PCIe Adapter。
- 后端镜像内源码版本为 `57da49afeadd66e343f798c551c02936bb0a68cc`（最新 `main`）；在干净 worktree 中用本机 Maven 构建 JAR 后打入 Java 17 运行镜像。
- 后端 `SERVER_ADDRESS=0.0.0.0`，发布 `0.0.0.0:18106 -> 8080/tcp`；MySQL 只绑定 `127.0.0.1:13309`，不对 B 开放。
- `DEMO_ENABLED=true`、`FILE_STORAGE_DIR=/app/data/files`；专用目录 `D:\Docker\P06LAN\R2\files` 挂载到容器 `/app/data/files`。
- 全新隔离数据库 `driveflow_perf_p06lanr2`，新 Docker 卷 `driveflow_p06lanr2_driveflow_mysql`，于本轮新建。Windows 防火墙入站规则只允许 B 的 `10.140.185.61` 访问 TCP `18106`；Docker Desktop 自带的宽泛入站规则在测试期间禁用。
- 测试后只做只读查询，**没有删除、重建或清空数据库和文件目录**，保留现场供复核。

## 落库核对结果

| 核对项 | 实际结果 |
| --- | --- |
| `file_asset` 总行数 | 30 行，ID 范围 `1..30` |
| 用途分布 | `VEHICLE` 15 行，`HANDOVER` 15 行 |
| 格式分布 | `image/png` 15 行，`image/jpeg` 15 行 |
| 每行字节数 | 全部为 5,242,880；最小值与最大值均为 5,242,880 |
| 上传者 | 30 行 `uploader_id=2`，对应用户 `admin`、角色 `ADMIN` |
| `admin_audit` | 30 行，全部为 `FILE_UPLOAD`、`target_type=FILE`、`actor_id=2` |
| 审计目标对应 | `FILE_UPLOAD` 的 30 个不同目标 ID 与 30 条 `file_asset` 记录一一对应 |
| 文件目录 | `D:\Docker\P06LAN\R2\files` 有 30 个普通文件、0 个子目录 |
| 文件大小合计 | 30 个文件均为 5,242,880 字节，合计 157,286,400 字节 |
| 数据库存储键与磁盘文件 | 30 个 `storage_key` 全部命中，缺失 0、多余 0、大小不一致 0 |
| 其他本轮数据 | `rental_order=0` |

A 侧健康检查经 `http://10.140.185.98:18106/api/v1/health` 返回 HTTP 200、`code=OK`、`status=UP`；管理员 `admin` 经同一地址登录返回 HTTP 200、`code=OK`、角色 `ADMIN`。证据图不包含管理员口令。

## 证据图

下列 PNG 由 A 机实际只读查询输出渲染为终端证据图，原始文本一并保留。

### 监听地址、5 GHz 网络、健康检查与管理员登录

![测试后监听地址、健康检查和管理员登录](A-P06LAN-R2-5G-final-listening.png)

### 仅允许 B 访问 18106 的 Windows 防火墙规则

![测试后仅允许 B 访问 18106 的防火墙规则](A-P06LAN-R2-5G-final-firewall.png)

### 测试后数据库与文件目录核对

![测试后数据库与文件落库核对](A-P06LAN-R2-5G-final-db-reconcile.png)

原始文本：[监听与登录](evidence-final-listening-r2-5g.txt) · [防火墙](evidence-final-firewall-r2-5g.txt) · [落库核对](evidence-final-db-reconcile-r2.txt)

## 验收边界

这些材料证明本轮 30 个文件已成功写入全新隔离库和 A 侧专用目录，且审计与文件数量、大小一致，A 侧环境与访问控制符合本轮双机测试安排。它们不单独证明上传时延、回读耗时或 P90 达到门槛，相关结论应以 B 侧完整实测记录为准；手机热点属于临时 Wi-Fi 网络，不是固定局域网，正式 P06 验收仍须如实记录网络类型并由 B、D 完成人工确认。
