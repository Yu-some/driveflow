# P06 AI 辅助独立复核记录（2026-12-30）

本文件是 **AI 对已生成证据的一致性复核**，不是 B 或 D 的人工确认。它不填写 [manual-confirmation.md](manual-confirmation.md) 的勾选和签名；B、D 本人查看回读文件并签认的步骤仍未完成。

## 复核对象

- B 端生成的 [upload-summary.json](upload-summary.json)。
- 本轮回读目录：`D:\软件系统开发\driveflow-quote-merge\server\target\perf-c\c-upload-2026-12-30T024709709Z\readback\`。
- 回读文件清单 [b-readback-manifest.json](b-readback-manifest.json)。
- 独立复核脚本 [verify-p06-evidence.mjs](../../../tests/perf/verify-p06-evidence.mjs)。

## 复核方法与结果

1. 用独立脚本从 `upload-summary.json` 的逐文件记录重算统计，再与声明的汇总值比较：
   - 上传记录 30 条，`VEHICLE` 15 条、`HANDOVER` 15 条，PNG 15 条、JPEG 15 条，文件编号为互不重复的 1–30；
   - 30 条均为 HTTP 201、`code=OK`、`ok=true`、`technical=false`、文件大小 5,242,880 字节、技术错误 0、非预期错误 0；
   - 重算上传平均/ P90 / P99 / 最大为 `998.31 / 1564.62 / 1812.38 / 1812.38 ms`，与声明值一致，P90 ≤3,000 ms；总字节数 `157,286,400`，有效吞吐 `5.01 MiB/s` 与声明值一致；
   - 车图回读 15 行、交接照片回读 15 行，逐条关联上传编号，均 HTTP 200、字节数一致、`sha256Matched=true`；重算车图平均/P90/最大为 `595.58 / 687.54 / 797.63 ms`，交接照片为 `496.15 / 578.25 / 645.64 ms`，均与声明值一致；匿名读交接照片 401 抽查通过。
2. 对磁盘上实际保存的 30 个回读文件重新计算 SHA-256，并与声明的源夹具哈希比较：
   - PNG（8×8 基图加合法填充）与 JPEG 分别 15 个，SHA-256 与源夹具一致 **30/30**；
   - PNG/JPEG 文件头魔数检查 **15/15、15/15** 通过；
   - 用 Pillow 对 30 个文件分别执行 `verify()` 后重新打开并 `load()`：**30/30 可解码**，格式为 PNG 15、JPEG 15，尺寸均为 8×8；
   - 回读目录文件数 30、总字节数 157,286,400，无额外子项；磁盘哈希与 `b-readback-manifest.json` 的 30 条记录一致 **30/30**。
3. 对网络字段作一致性检查：`apiHost=10.140.185.98`、`targetHost=10.140.185.98`、私有 IPv4、`loopbackTarget=false`、`sameHostTarget=false`、`sameSubnetTarget=true`、出口接口 `WLAN`、源地址 `10.140.185.61`、网卡 `Intel(R) Wi-Fi 6E AX211 160MHz`、连接方式 `Wi-Fi`、协商带宽 `780 Mbps` 记录齐全。
4. 负向测试：把汇总副本中的 `upload.p90Ms` 改为 `1` 后运行同一校验脚本，退出码为 1、`failureCount=1`，首个失败为“upload.p90Ms 不一致（声明 1 / 重算 1564.62）”，确认校验器不是无条件通过。
5. 凭据/令牌扫描：对本复核记录以外已生成的证据目录 8 个文件和复核脚本共 9 个文件扫描测试口令字符串、Bearer 令牌、`accessToken`/`refreshToken` 字段及管理员口令环境变量赋值，命中 0。

机器可读结果见 [ai-review-result.json](ai-review-result.json)（校验器退出码 0、`failureCount=0`）和 [ai-pillow-decode.json](ai-pillow-decode.json)（30/30 解码成功）。

## 复核边界

- 本记录只证明 B 端生成的汇总与其回读文件、清单、源夹具哈希之间的一致性；它没有重新连接 A 或重新执行上传。
- 本记录不能证明 B、D 已实际查看回读文件，也不能替代两人的本人确认；[manual-confirmation.md](manual-confirmation.md) 的勾选和签名保持空白。
- A 端测试后的 `file_asset`、`admin_audit`、专项文件目录核对和截图仍需 A 提供；本轮网络为手机 5 GHz 热点，是否为固定局域网需要评审口径确认。
- B 端终端截图是依据同次测试保存的终端输出在真实 PowerShell 窗口回放的截图；为公开仓库脱敏，截图已裁去底部命令提示符及本机用户名，只保留测试输出区。本复核未对其做 OCR 或真实性鉴定；原始终端输出见 [b-terminal.txt](b-terminal.txt)。
