# P06 双机实测 B 端与人工确认证据索引（2026-12-30，5 GHz 热点）

[Issue #1](https://github.com/Yu-some/driveflow/issues/1) · [C 线性能验收](../C-账号文件消息性能验收.md#nfr25--p06-双机实测2026-12-305-ghz-热点ai-自动实测) · [A 侧证据](../C-P06双机证据-20261230/README.md) · [P06 双机操作单](../P06-双机实测操作单.md)

本目录归档 2026-12-30 第二轮 P06 的 B 端自动实测与复核材料。服务端为电脑 A `LAPTOP-7CU0HLUJ`（`10.140.185.98/24`）`main` 提交 `57da49a` 的新隔离环境，客户端为电脑 B `LAPTOP-I64HES37`（`10.140.185.61/24`）纯 HTTP 客户端，经同一 `OPPO Reno12` 5 GHz 手机热点；B 不连接 MySQL。**手机热点是临时 Wi-Fi，不是固定局域网；本轮是 AI 自动实测，B、D 人工签认未完成。**

| 文件 | 内容 |
| --- | --- |
| [upload-summary.json](upload-summary.json) | B 端完整逐文件结果与聚合：`passed=true`、`acceptance.formalP06=true`、`apiHost=10.140.185.98`、出口 WLAN、链路速率 780 Mbps；上传 30/30，平均 998.31、P90 1,564.62、最大 1,812.38 ms，技术错误率 0%；车图匿名回读 15/15（平均 595.58、P90 687.54 ms），交接照片管理员回读 15/15（平均 496.15、P90 578.25 ms），MIME/字节数/SHA-256 全部一致；匿名读交接照片 401 |
| [b-terminal.txt](b-terminal.txt) 与 [b-terminal-screenshot.webp](b-terminal-screenshot.webp) | B 端测试终端完整记录和回放截图；不包含令牌或口令 |
| [b-readback-manifest.json](b-readback-manifest.json) | 30 个回读文件的 SHA-256 与字节数清单 |
| [environment.md](environment.md) | 两端主机名、地址、网卡、5 GHz 热点、端口和隔离环境；也明确记录本轮不是固定局域网 |
| [manual-confirmation.md](manual-confirmation.md) | B 对车图与整体结果、D 对交接照片的待签认表；当前姓名、时间、签名仍空，不得写成已签 |
| [ai-assisted-review.md](ai-assisted-review.md)、[ai-review-result.json](ai-review-result.json)、[ai-pillow-decode.json](ai-pillow-decode.json) | AI/程序独立复核：从逐文件记录重算统计，核对 30 个回读文件 SHA-256 与源夹具、清单一致，Pillow 实际解码 30/30；只是程序复核，不替代 B/D 本人查看和签字 |

服务端测试后的数据库、审计和文件落盘核对已另档：[A 侧证据](../C-P06双机证据-20261230/README.md)（`file_asset` 30 行、`admin_audit` 30 条一一对应，30 个 `storage_key` 全命中，缺失/多余/大小不符均 0）。B 端原始 30 个回读文件共 157,286,400 字节只留本机，不提交仓库。

**结论口径。** 自动结果证明该 5 GHz 热点双机轮次上传达到 P90 ≤3,000 ms、30/30 成功、回读全一致；不能把它写成有线固定局域网验收，也不能在 B/D 签认为空时表述为 P06 最终验收通过。最终提交 `765df29` 的固定 LAN 复跑仍为阻塞项，详见 [C 最终提交测试收口](../C-最终提交测试收口-20261230.md#5-p06-图片上传已有双机证据与本轮边界)。
