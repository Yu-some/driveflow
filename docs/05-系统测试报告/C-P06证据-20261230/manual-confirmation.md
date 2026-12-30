# P06 B、D 人工确认表（2026-12-30，5 GHz 热点轮次）

本表用于 B、D 两名同学对回读结果作人工确认。自动化脚本的核对结果不能代替本人查看回读文件。签认前请勿填写“确认”勾选。

## 自动实测记录

- 测试对象：两台独立物理电脑，B（`LAPTOP-I64HES37`）通过 `OPPO Reno12` 5 GHz 热点访问 A（`LAPTOP-7CU0HLUJ`，`10.140.185.98:18106`）。
- 服务端版本：`main` 提交 `57da49afeadd66e343f798c551c02936bb0a68cc`。
- 自动汇总：[upload-summary.json](upload-summary.json)；B 端终端记录：[b-terminal.txt](b-terminal.txt)、[b-terminal-screenshot.webp](b-terminal-screenshot.webp)；回读文件 SHA-256 清单：[b-readback-manifest.json](b-readback-manifest.json)。
- AI 辅助一致性复核（不是人工确认）：[ai-assisted-review.md](ai-assisted-review.md)、[ai-review-result.json](ai-review-result.json)。
- B 端回读文件在本次机器上的位置：`D:\软件系统开发\driveflow-quote-merge\server\target\perf-c\c-upload-2026-12-30T024709709Z\readback\`，共 30 个文件、157,286,400 字节。

| 阶段 | 成功/样本 | 平均 ms | P90 ms | 最大 ms | 自动核对 |
| --- | ---: | ---: | ---: | ---: | --- |
| 管理员顺序上传（30×5 MiB） | 30 / 30 | 998.31 | 1564.62 | 1812.38 | 0 技术错误、0 非预期错误；P90 ≤3,000 ms |
| 匿名回读车辆图 | 15 / 15 | 595.58 | 687.54 | 797.63 | MIME、字节数、SHA-256 全部一致 |
| 总部管理员回读交接照片 | 15 / 15 | 496.15 | 578.25 | 645.64 | MIME、字节数、SHA-256 全部一致 |

另外：脚本匿名读取交接照片返回 401（符合预期）；PNG 文件 SHA-256 为 `8d76bf7b23e4a47949df815bbcf80d7d751d3df8489dbb27200d0ae826049880`，JPEG 文件 SHA-256 为 `c3fb18cc190f4a7f80f34dd632dad3687398a43db2d2bef48799c691e2a37ffd`。

## B 人工确认（车图回读及本轮整体结果）

请本人打开 `upload-summary.json`、终端截图和 `readback/vehicle-*.png|jpg`（15 个车图文件）核看，并填写：

```text
[ ] 已核看 upload-summary.json，确认上传 30/30、P90 1564.62 ms、技术错误率 0%
[ ] 已核看 15 个车图回读文件，确认文件可打开、内容/文件信息与记录无异议
[ ] 已确认本轮由电脑 B 独立通过局域网访问 A，不是同机回环
发现的问题（没有则不填）：

确认人（姓名 / 角色）：____________________
确认日期和时间：__________________________
本人签名：________________________________
```

## D 人工确认（交接照片回读）

请本人打开 `readback/handover-*.png|jpg` 中的 15 个交接照片文件核看，并填写：

```text
[ ] 已核看 15 个交接照片回读文件，确认文件可打开、内容/文件信息与记录无异议
[ ] 已核看 upload-summary.json 中 handover 回读统计（15/15，SHA-256 全部一致）
发现的问题（没有则不填）：

确认人（姓名 / 角色）：____________________
确认日期和时间：__________________________
本人签名：________________________________
```

## 复核边界

本表只记录 B、D 对回读结果的人工确认。A 端还需要完成测试后的 `file_asset`、`admin_audit`、专项文件目录落库核对，并提供 5 GHz 热点下 A 端监听/防火墙/版本截图。手机热点是临时热点网络，不是有线固定局域网，正式验收口径和 Issue #1 勾选由负责人确认。
