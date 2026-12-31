# 过程记录模板

开发任务和审查人见[四人开发分工](../../BACKLOG.md#四人开发分工)。从第一次任务开始记录，复制所需表到阶段记录或 PR。没有发生的活动保留空白或标明未进行。报告中的人员、日期、测试数据和贡献比例必须可以追溯。

## AI 使用说明

| 阶段与日期 | 责任人 | 工具及版本 | 任务与输入摘要 | 生成内容及文件 | 人工验证方法与结果 | 学生修改 | 关联提交或 PR |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 立项与需求准备 | 组长待复核 | Codex，具体客户端版本待核对 | 依据 2026 版指导书选题 8 初始化项目 | 仓库文档、任务及协作模板 | 尚待团队逐条核对指导书和算例 | 尚未记录 | 初始文档提交 |

每阶段分别记录实际使用情况，注明接受、修改或弃用的内容。AI 自检与学生人工验证分开写，不上传含凭据的提示词和会话。未经理解、人工验证和必要修订的产出不能直接作为课程成果。

### 本轮需求与设计修订

本轮工具为 OpenAI Codex，客户端包版本 26.1218.6710.0，随附 CLI 0.180.0-alpha.5.1。该版本仅适用于本轮。早期工具版本仍需原作者确认。

| 阶段 | AI 辅助内容 | 学生核验和修改记录 |
| --- | --- | --- |
| [需求](../02-需求规格说明书/需求规格说明书.md) | 补充后台维护用例、性能指标、接口、约束及报价场景 | 待记录核验人、日期、逐项对照结论、实际修改及关联提交 |
| [设计](../03-设计规格说明书/设计规格说明书.md) | 对齐审批与收款职责，补全人员外键图、审批消息及收款摘要 | 待记录核验人、日期、图表与字段复核结果、实际修改及关联提交 |

本轮工具检查已核对 UC07–UC10 的五项规约和 NFR01–NFR08 的测试对应关系。三张 E-R 图中的 21 条外键关联与数据字典及 V1 建表脚本一致。预约、审批、收款三组鲁棒图和序列图的对象及编号消息一致。使用 Ajv 对订单详情与结算响应模型执行 12 组样例校验，结果均符合预期，覆盖未入账、已入账、凭证缺失、时间与金额格式错误及额外私有字段等情形。检查范围限于文档与接口模型，实际请求、并发和通知时效待联调验证。

### 2026-12-28　A 组订单与性能实验

使用 OpenAI Codex（Windows 客户端 26.1218.6710.0）辅助核对 #3、#11、#15、#16，设计订单数据、实现压测脚本和数据库核对，定位车辆下架漏查远期订单的问题并补充回归。自动检查过程和结果见[联调记录](../04-系统实现及部署报告/M04-预约审批与联调.md)及[实验复现方法](../../tests/perf/历史订单实验.md)。本条只记录工具工作。A 对 B 的人工审查、D 对 A 的人工审查、学生自主修改和贡献比例均待本人按实际情况补记。

## 站会与决策

| 日期 | 参与人 | 已完成及链接 | 下次交付 | 阻塞和解决人 | 决议与后续检查 |
| --- | --- | --- | --- | --- | --- |
| | | | | | |

## 用例、缺陷和复测

| 需求与用例 | 环境及提交号 | 输入与步骤 | 期望 | 实际和证据 | 测试人及时间 | 缺陷、修复 PR 与复测结论 |
| --- | --- | --- | --- | --- | --- | --- |
| | | | | | | |

## 性能实测

| 接口和版本 | 并发及轮次 | 样本数 | 平均 ms | P90 ms | TPS | 错误率及分类 | 数据库核对 | 报告位置 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| | | | | | | | | |

## 个人贡献与评审

| 成员 | 负责需求 | 分支、提交次数与代表提交 | 参与评审的 PR | 提出或修复的问题 | 文档和测试证据 | 实际占比与依据 |
| --- | --- | --- | --- | --- | --- | --- |
| | | | | | | |

个人贡献同时考虑实现、测试、文档、协调及评审。学号等个人资料在提交给教师的最终报告中补充。

## 文档归档与开发准备

本轮由 Codex 辅助按报告章节整理 Markdown、插图、可编辑图源、原型截图及模块说明。参考 [digital-bank-core 文档目录](https://github.com/liujiang781/digital-bank-core/tree/main/docs) 的分章方法，实际需求编号和业务约束来自汽车租赁选题。人工复核与真实开发贡献仍待记录。

## 本轮设计准备

| 阶段 | 生成或修改内容 | 工具检查 | 仍需人工完成 |
| --- | --- | --- | --- |
| 计划与需求 | Codex 辅助统一范围、进度、需求和用例 | 对照 2026 版指导书及第三讲课件 | 核定课程日期、内容取舍和算例，记录实际修改 |
| 开发分工 | Codex 辅助整理[四人任务和审查安排](https://github.com/Yu-some/driveflow/pull/7) | 核对 F01 至 F13 的负责人和审查人 | 依据实际提交、评审和测试补充个人贡献 |
| 系统设计 | Codex 辅助整理架构视图、UML、字典、BPMN 和接口 | 检查课件记法、文件结构及 OpenAPI 设计稿 | 对照第四讲和实际开发环境核准约束 |
| 界面设计 | Codex 辅助制作独立 HTML 原型、原创插图和场景 | 见 [自动走查记录](../04-系统实现及部署报告/原型/走查记录.md) | 安排真实用户走查，记录可用性问题 |

未填写人员、版本、会议及评审的内容不得视为完成。

### 2026-12-28 C 线实现与验证（AI 自检）

本轮用户补充了《软件系统开发实践》项目实践指导书（2026版），并要求继续 `feat/1-account-files-news-message` 的未提交工作。以下仅记录本次 AI 编码代理实际执行与生成的内容，**不是学生人工验证、个人贡献或评审结论**；责任成员、人工核验修改和提交号待团队补填。

| 项目 | 实际情况 |
| --- | --- |
| 工具与版本 | DeepSeek Harness Web GUI 编码代理，模型 deepseek-flash；Node.js 24.22.3、pnpm 11.28.5、Microsoft Edge 159.0.4402.78 headless 仅用于自动检查 |
| 任务与输入摘要 | 按四人分工 C 负责的 F01、F02、F05、F09（含 E01 权限/审计与 E04 消息补读）接续既有未提交代码；依据 M01/M02/M06、接口规范、OpenAPI、指导书与项目 AGENTS.md 补齐实现、测试和交接记录 |
| 后端生成/修改 | `modules/user` 注册、资料、账号维护、审计、文件上传读取；`modules/news` 公开与后台管理；`modules/message` 提交后 WebSocket 刷新、去重与重连兼容；公共安全配置、分页 DTO、异常映射与配置。无新增数据库迁移 |
| 前端生成/修改 | `api/user.ts`、`news.ts`、`message.ts`、`file.ts`；注册、个人资料、账号管理、资讯管理/公开详情、图片上传页面；路由、布局导航、未读刷新、公开访客入口、首页资讯与优惠公告；Vite/Nginx WebSocket 代理配置 |
| 自动测试与证据 | 新增 `AccountIntegrationTest`、`FileAccessIntegrationTest`、`NewsIntegrationTest`、`MessagePushIntegrationTest`。JDK 21.0.13 / MySQL 8.0.46 隔离测试库下 30 项通过、0 失败 0 跳过；JaCoCo 总行覆盖 922/1029=89.6%，`modules.message` 79.5%、`modules.news` 99.3%、`modules.user.*` 86.7%～100%。详见 [C 线联调记录](../04-系统实现及部署报告/M01-账号文件与资讯消息-联调.md) |
| 前端自动检查 | `vue-tsc --noEmit`、`eslint src --max-warnings 0`、`vite build` 均通过。headless Edge 对注册→资料→消息→退出→管理员账号维护/停用/启用→资讯发布→访客详情→撤下→伪装图拒绝→PNG 上传→私有凭证预览做了界面冒烟，未捕获页面异常；关键截图在 `docs/04-系统实现及部署报告/运行截图/c-*.png` |
| 本轮 AI 自检发现并修正 | 注册后同一 MyBatis 会话读到插入前缓存导致“注册后未找到账号”；MyBatis 局部缓存会让同文更新回读旧值（改用行锁查询后再更新）；WebSocket 路径 `/messages/stream` 被 MVC 路径变量抢先匹配为 405（PATCH 仅匹配数字主键）；静态公开资讯路由缺少 `section` 参数导致一直加载（由路由路径推断栏目）；日期输入只能传值不能清空到期时间（增加显式 null/存在标记并同步 OpenAPI） |
| 学生人工验证与修改 | 尚未记录。须由责任人理解并复核关键逻辑、执行或复跑测试、确认界面与措辞、补非作者评审及实际提交/PR 记录后，才能计入个人贡献 |
| 关联分支/提交 | `feat/1-account-files-news-message` 工作区改动，本轮未创建提交或 PR |

指导书特别强调的分阶段 AI 使用披露、人工验证、核心模块覆盖率 ≥50%、安全基础测试与不伪造过程记录已纳入上述边界；测试数字来自本会话实际命令输出，未发生的站会、评审、部署和第二台机器重建仍为空白。

### 2026-12-28 C 线新增非功能与性能实测（AI 自检）

用户随后给出四人分工更新截图、Issue #1 新的非功能/性能验收要求和仓库地址，要求按 C 的 4 项新增需求及 P06 继续，但**先不推送，等本人审核**。本段只记录后续 AI 自检结果，不代表学生已完成人工核验、评审或签字。

| 项目 | 实际情况 |
| --- | --- |
| 分支与输入 | 从当时最新 `origin/main`（`dc6669d`）本地新建 `feat/1-c-nfr-p06`；读取 Issue #1 新增 NFR09、NFR19、NFR23、NFR25 与 PERFORMANCE 计划后实施；A 上传新内容后本地快进整合至 `eda9b79`，未 commit、未 push |
| 新增实现 | `common/AdminMonitorController` 管理员稳定性监测快照（PID/uptime/CPU/JVM 内存/线程/Hikari 池，匿名 401、普通用户 403）及 `AdminMonitorIntegrationTest`；接口规范同步说明 |
| 新增性能脚本 | `tests/perf/c-common.mjs`、`c-seed.mjs`（10,000 虚构用户）、`c-login.mjs`（NFR09 50 并发 30s 预热+120s 采样×3 轮）、`c-stability.mjs`（NFR23/P04-C 50 并发 30 分钟+分 5 批重登+资源采样）、`c-fixtures.mjs`/`c-upload.mjs`（NFR25/P06 30×5 MiB JPEG/PNG 上传、车图公开回读、交接所属用户回读、401/404 抽查）、`c-local-snapshot.mjs`（仅 C 本地预演用的 1,000 车/100,000 单辅助快照）及脚本说明 |
| AI 实际执行的环境 | Windows、AMD Ryzen 7 7730U 8C/16T、约 32 GB、JDK 21.0.13、MySQL 8.0.46 临时隔离库 `driveflow_perf`、Node.js 24.22.3；客户端/服务端/数据库同机 |
| NFR19 实测 | `perf00000`… 共 10,000 行 ACTIVE/USER、唯一用户名、摘要复制核对通过；三轮登录实际轮转全部账号并核对身份 |
| NFR09 实测（最终 A 快照复测） | 50 并发三轮采样 11,838/11,819/11,771 全部成功，P90 **624.847/631.897/636.767 ms**（阈值 ≤1,000 ms），技术错误率 0%，平均 506.18/507.01/509.55 ms，TPS 98.65/98.49/98.09；三轮共 35,428 采样+8,828 预热登录，44,256 个令牌摘要均只映射请求账号，覆盖全部 9,999 个 `perfuser…` 账号，响应脱敏与 JWT subject/version 逐条核对。此前的 C 本地预演三轮 P90 666.684/701.497/706.243 ms 作为历史留存 |
| NFR23 实测（最终 A 快照复测） | 50 并发连续 1,800 秒，336,534 次混合只读请求全部成功，平均 14.34 ms、P90 28.28 ms、P99 44.60 ms、TPS 186.96，技术错误率 0%，84,134 次本人订单读取均非空且与快照一致；5 批共 50 次重登全部成功，初始认证 50/50、重登 50/50；361 个监测样本（每 5 秒）0 失败、PID 37028 恒定、uptime 单调增长，无崩溃/重启；观察到 Hikari 活跃连接峰值 10、等待线程峰值 13 但无业务失败。此前 C 本地预演 340,046 请求/PID 34476 作为历史留存 |
| NFR25 / P06 实测 | 30 个精确 5,242,880 字节有效 PNG/JPEG（车图 15、交接 15）全部上传成功，平均 60.50 ms、P90 62.49 ms、最大 95.10 ms；车图匿名回读 15/15、交接所属用户回读 15/15，MIME/字节数/SHA-256 全一致；匿名 401、非所属 404；但为同机回环，非固定局域网正式验收 |
| 回归/覆盖率 | 快进整合 A 的 `eda9b79` 后后端 49 项通过、0 失败 0 跳过（新增监测测试 1，另含 A/B 新增与修订回归）；JaCoCo 总行覆盖 1,101/1,217=90.5%，`common` 91.9%、`message`79.5%、`news`99.3%、`user.*`92.6%。前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、`vite build` 均通过 |
| 证据与限制 | 详细报告 [C 线性能验收](../05-系统测试报告/C-账号文件消息性能验收.md)；脱敏汇总在 `docs/05-系统测试报告/C-性能证据-20261228/`（最终 A 快照结果 `a-official-login-summary.json`、`a-official-stability-summary.json`、`a-official-seed.json`），覆盖率截图 `c-jacoco-20261228.png`；原始逐请求/监测文件仅留本地 `server/target/perf-c`，不含令牌落盘。P06 固定局域网独立客户端复跑、B/D 人工确认、学生理解复核/非作者评审均未完成 |
| A 上传后的复用核查 | 拉取 `origin/main` 发现 A 的 #17/#18：`lab.mjs`/`history.sql` 生成 10k 普通用户+1k 车+100k 历史单（含457,360事件、171,572交接、85,786入账），A 报告已完成 P01–P05 并注明 C 的 NFR09/30 分钟/资源监测另测。本地 stash→快进→restore 解决三处文档冲突；C 的 `c-login`/`c-stability`/`c-upload` 适配 `perfuser0…` 账号规则与自动回读账号选择。按 A 的 `lab.seed(100000)` 重建快照后先做兼容冒烟（登录10并发539/539、P90 120.983 ms；稳定性10并发45秒1,687/1,687、0错误、PID不变；上传4×5 MiB全成功P90 122.64 ms、回读各2/2）。随后用户确认“直接跑”，在清空重建的 `driveflow_perf_a` 上运行 `c-login` 默认参数三轮与 `c-stability` 默认 50 并发 1800 秒，均通过并把脱敏汇总归档，结果见上两行及报告 |
| AI 自检修正 | 种子脚本 MySQL 派生表别名/UTF-8 换行输出修正；PNG 填充块长度修正并用 Pillow verify/decode 确认 PNG/JPEG 均精确 5,242,880 字节且可解码；登录汇总将“唯一令牌摘要数”与“覆盖账号数”分开标注；稳定性汇总区分业务 1,800 秒与含监测收尾的脚本总时长 |
| 学生人工验证与贡献 | 尚未记录。分支未提交、未推送，须责任人审核并复核关键指标、决定是否采用及补实际修改、PR 和评审记录 |

指导书要求的性能优化前后对比仍以 P01 为核心接口由 B/A 负责；C 本轮记录的是自测基线和资源观察，没有把未做的优化对比或未发生的 LAN/团队验收写成已完成。A 的正式快照上 C 的完整三轮登录与 30 分钟持续运行已于本轮正式复测完成（均通过，数值见报告与归档 JSON）；仍待完成的是 P06 固定局域网独立客户端复跑、B/D 人工确认、A 汇总整组 P04 以及学生人工复验/非作者评审。

### 2026-12-28 交接凭证跨模块边界补丁（AI 自检）

用户转来 D 的 PR #19 交付截图并要求检查 C 负责范围。AI 拉取到 #19、#20 已分别合入 `origin/main` 的 `5870447`、`19a0004`；审查发现 `HandoverService.linkPhotos` 直接查 C 的 `file_asset.scope`，且 D 集成测试与 `tests/perf/handover.mjs` 用直接 INSERT 的伪文件元数据，绕过真实上传。经用户“那你直接补吧”授权，在本地新分支 `fix/1-handover-photo-boundary`（未提交、未推送）补：C 的 `FileStorageService.requireHandoverPhoto` 统一校验空白/编号/存在/用途/实际落盘并返回规范主键；D 注入并调用该方法、`HandoverInput.photoIds` 加 `@NotNull`、空列表合法而空白/非法编号 400；D 测试改为真实上传，新增错误用途/缺失文件/空白/非法/不存在编号/null 与回滚验证，及管理员真实 multipart 上传→checkout→所属用户回读同一字节、非所属 404/匿名 401 的跨模块用例；D 性能脚本改为每单真实 `POST /files` 取得独立编号并核对 n 条关联，未重跑完整 JMeter 五场景。实际验证：定向 `DModuleIntegrationTest` 5 项通过；全量 58 项通过、0 失败/错误/跳过；JaCoCo 1,249/1,381=90.4%，handover 54/59=91.5%、user.file 114/129=88.4%、settlement 26/27、statistics 52/62、trace 27/28；`handover.mjs` `node --check` 通过；测试真实上传的隔离存储目录清理后为空。详细记录见 M01 联调报告的补丁段与 C 性能报告。以上仍为 AI 自检，学生人工复验、非作者评审、提交/推送待负责人完成。

### 2026-12-28 交接压测上传响应断言修正（AI 自检）

用户随后要求将补丁推送，分支已提交 `7700785` 并合入 `origin/main` 的 `cd18c21`（PR #21）。D 的交接反馈指出：`HandoverService` 实现已对齐 main，但 `tests/perf/handover.mjs` 的 `uploadHandoverPhoto` 错把 `FileController.upload` 响应当作直返 `FileData.Uploaded`；实际控制器返回 `ApiResponse<FileData.Result>`，`data` 只有字符串 `id`。AI 核对 `FileController.java` 与 `FileData.Result(String id)` 属实，在新本地分支 `fix/handover-upload-result`（基于 `cd18c21`，未提交、未推送）把三处断言改为检查 `result.data.id` 为正整数字符串后直接返回，不再读取 `data.scope`/`data.mimeType`；控制器契约不改，既有 Java 跨模块测试仍按字符串读取 id。`node --check` 通过，本轮未由 C 重跑五场景。D 反馈其在仅改这三处断言的本地副本上按真实上传口径重跑：checkout 50并发平均132.44/P90 181 ms/TPS 271.74，return 50并发122.74/171/282.49，settle 50并发112.72/159/297.62，统计50并发112.56/114/438.60，时间轴100并发91.17/117/787.40，错误率均0%；落库0在租、0待结算、50已结算、50结算单、出/还车事件各50、凭证关联50，`uploaded photo links=[50,50]`。该组为 D 反馈数据，已注明来源写入 M01 与 C 报告补丁段，不当作 C 本轮亲测；仍需 D 将原始报告/结果归档、学生人工复核与评审。

### 2026-12-29 多门店授权、通知与独立会话（AI 自检）

用户给出下一轮四人分工截图并要求 C 按仓库新要求推进。AI 拉取 `origin/main` 至 `c3f1c5f`（含 PR #26 多门店 V1→V2 迁移、PR #27 分工/事务契约、NFR26–NFR40），创建本地 `feat/1-c-multistore-next`，只做本地的代码、回归与脚本，未提交、未推送、未勾选 Issue。审查发现门店 ADMIN 上传的 HANDOVER 文件一旦被 HQ 关联到其他门店订单，原上传者仍能读取；已收紧 `FileStorageService.download` 为未关联时允许上传者预览、关联后仅按订单取车店/约定还车店范围或总部读取。`StoreController.assign/review` 增加业务层总部身份守卫（HTTP 路由原本已限总部），避免直接调用绕过角色/门店范围。

新增 `MultistoreAccessIntegrationTest` 3 项真实 JWT 回归（分配门店→旧 USER 令牌401；调店/解绑旧令牌401、新令牌403/仅本店；缺 storeId400、改总部409；四类身份订单/事件/流程/列表/审批/交车/还车/结算/私有凭证边界；无关店上传者关联后404；门店 token 审批调度403、总部审批成功）。扩展 `MessagePushIntegrationTest` 1 项取车店审批测试：通过/拒绝分别计时、拒绝原因可见、同键重试无重复事件/消息/提示、断线期间拒绝落库且重连补读3条无重复。最终全量68项通过，0失败/错误/跳过；JaCoCo 1,499/1,679=89.3%，user.*278/298=93.3%，message101/127=79.5%，store46/89=51.7%。最新全量日志的本地通知观测：通过54 ms、拒绝61 ms（多次运行分别39～67、44～99 ms，均<10s，不能当作跨机前端时延）。新增 `c-common.openIndependentSessions` 与 `c-session-pool.mjs`，在升级到V2的A快照上实测200/200普通用户独立会话、唯一用户ID/令牌哈希、200/200本人订单探测；汇总归档 `C-多门店证据-20261229/`。未运行P08/P10完整业务负载，未重跑P06 LAN；这些待A/D/B与人工复核完成。详细报告见 `docs/05-系统测试报告/C-多门店权限消息与独立会话验收.md`。

## 前三章评审后的多门店补充

Codex 依据课程指导书和组内多门店草稿，补齐了授权解除与会话、按路线查可用日历、还车预约到期、组件依赖、升级恢复和验收安排。采用隔离副本验证，保留已有车辆分页检索实现。

自动验证记录如下。

- MySQL 8.4.13 的全量后端验证通过 64 项测试，零失败、零错误、零跳过。Windows 本机用 JDK 21 编译 Java 17 目标。使用 `mvn -o -B -ntp -Djacoco.skip=true -DforkCount=0 verify`，设置 `RUN_MYSQL_TESTS=true` 并连接空测试库，Flyway 自动执行 V1、V2。
- 另在隔离库创建 V1 历史样本并执行 V2。7 项断言通过，核对 20 张业务表、原单店归属、报价快照与待审流程引用、交接照片引用、历史结算和原总部账号。
- 前端 lint、类型检查与 Vite 生产构建通过。打包应用在空演示库启动后成功读取 6 家门店与 54 个营业时段。专项性能 P07–P10、数据库与文件的完整恢复演练，以及成员人工评审仍需按实际情况记录。

## 2026-12-29 A 组事务与验收

Codex 辅助复现到期单笔故障、调整调度锁顺序、补充并发和回滚用例，并执行隔离 MySQL 回归、专项负载和配对恢复演练。P10 预演发现总部统计拖慢同一服务上的其他请求，按门店汇总改写查询后复测，保留原有统计口径和分店权限。相关脚本、实测结果、原单店 P04 汇总及待评审事项见 [A 组多门店专项验收](../05-系统测试报告/A-多门店专项验收.md)。学生对改动的复验、B 模块的人工签收与 D 的交叉评审按实际发生情况补录。

## 2026-12-29 晚 C 租车升级 C5 会员前端

用户要求继续 C 的租车升级工作。AI 在 `feat/1-c-service-workbench` 上补 C5 前端，并新增本人评价只读接口 `GET /me/reviews`（仅 USER 本人，按 id 倒序；补充本人可见、他人列表为空、门店账号 403 的断言）。会员中心页 `/portal/member` 含积分明细、我的收藏、订单评价、我的券包；`PortalHome` 收藏由 `sessionStorage` 改为后端 `/me/favorites` 同步；订单详情对已结算本人订单接入 `OrderReviewPanel`；预订页展示公开车辆评价分页；个人资料页与布局菜单加入口。券包只展示「待 B 的优惠规则与券资格接口对接」说明，没有伪造优惠券，也没有实现领券、核销。

自动验证：`vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 退出 0；`MultistoreAccessIntegrationTest` 6 项通过；隔离 `driveflow_test` 上全量 MySQL 共 18 个测试类 89 项通过，0 失败/错误/跳过。Vite 构建在收紧的沙箱中曾因 esbuild 子进程 `spawn EPERM` 失败，放宽本次构建权限后完成；未做浏览器人工验收，未取得 B 的优惠券接口。

PR 提示与最新 main 有三处冲突（C 实施记录、`OrderDetail.vue`、`BookingView.vue`）。AI 合并 `origin/main`（a4e44a7）时，保留本轮最新实施记录；`OrderDetail.vue` 同时保留 C5 的 `OrderReviewPanel` 与 A 的 `OrderChangePanel`；`BookingView.vue` 同时保留 A 的分时 payload 与 C5 的评价区。合并后前端类型检查、Lint 和生产构建再次通过，隔离 MySQL 全量 20 个测试类 112 项通过（0 失败/错误/跳过）。

PR #47 随后被合入 main，B 的 PR #50 也合入（main 到 `2c6e389`）。检查 GitHub Actions 发现 `Test and package server` 失败：D 的 PR #49 与 B 的 PR #50 都新增了 Flyway V11，本地复现为 `Found more than one migration with version 11`；同时两个迁移都给 `store` 加 `self_return`，且分别用 `self_checkout`/`self_pickup` 表示自助取车。AI 在 `fix/main-ci-migration` 分支把 B 的门店迁移顺延为 `V13__store_map_and_self_service.sql` 并删重复列，D 的 V11 与 `SelfHandoverService`、`D3D4D5IntegrationTest` 统一使用 `self_pickup`，D 接口的 `selfCheckout` 响应字段保持不变。修复后在空库上 Flyway V1–V13 全部应用，隔离 MySQL 全量 **143 项通过，0 失败/错误/跳过**；前端 `vue-tsc --noEmit`、ESLint、Vite build 再次通过。详细原因与影响见 [主分支迁移冲突热修](../05-系统测试报告/主分支迁移冲突热修-20261229.md)。

## 2026-12-29 晚 C5 用户券包与持券资格（C 侧）

用户发出 B 的交接截图：B 已合入 V12 套餐与优惠券规则、叠加引擎和 `/promotions`，但「用户券包、持券资格、订单选券占用核销与取消返还」尚未闭环，需要 C5 提供 `eligibleCouponCodes`、A 在订单事务内接入 `PromotionPricing`。AI 从最新 `origin/main`（`5eb51f2`，已含 main 冲突热修）创建 `feat/c5-coupon-wallet`，只做 C 负责的用户券包与持券资格，不改 A 的订单状态机或金额入口。

新增 V14 `user_coupon`、`CouponWalletService`（`myCoupons`/`claim`/`eligibleCouponCodes`/`hold`/`redeem`/`release`）和 `CouponController`（`GET /me/coupons`、`POST /me/coupons/{code}/claim`）；hold 用 `FOR UPDATE` 与条件更新占用唯一券，release 只返还 HELD，redeem 后 USED 不返还；会员中心「我的券包」页签改为真实领券/券包 UI，展示 B 的 `/promotions` 规则、门槛、有效期与券状态。交接文档记录 A 的接入步骤。按 B 交接和实际边界，当前 A 的 `OrderService` 尚未传 `couponCode`/`packageCode`，页面不声称订单已可选择优惠券。

验证：新增 `couponWalletClaimsAreOwnerScopedAndOrderLifecycleHoldsThenReturnsOrRedeems` 集成测试（角色、未知/重复领取、跨账号、hold 幂等与冲突、release 返还、redeem 后不返还），定向 `MultistoreAccessIntegrationTest` 7 项通过；空 `driveflow_test` 库 Flyway V1–V14 共 14 个迁移一次应用到 v14，全量 **144 项通过，0 失败/错误/跳过**；前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 通过。未进行浏览器人工验收；A 的订单选券/占用/核销/返还与改单续租券处理仍未接入，C5 全链路尚未完成。

## 2026-12-29 晚 C1/C2/C3 收尾补齐

用户要求把上一轮清单中 C 能独立写的内容补齐、缺依赖的先告知。AI 从 `origin/main`（`e5d19c2`）建 `feat/c-message-trip-followup`：C1 新增总部账号列表的资格摘要接口 `GET /admin/driver-license-statuses` 和 `UserLicenseBrief`，UsersView 增加驾驶资格/有效期/即将到期提示，RegisterView 补充虚构测试样证提示；C2 新增 `order_reminder`（原 V16，按号段顺延为 V25）、`OrderReminderService`/`OrderReminderJob`（24 小时内到期/已逾期两类提醒，按 order_id+order_version+kind 去重，续租改单版本递增后重算），在 `PaymentService.pay`/`retry`/`refundOnClosed` 与实际由 `OrderService` 调用的 `OrderPaymentPort.refundOnClosed` 写付款成功、退款/解冻事件和站内信，并补 OrderDetail 时间线标签；TripView 按 timeModel 区分时分/自然日截止、显示地址和取还指引、增加地图导航与跳转订单详情办理续租改约的入口；C3 在 OrderAfterSalesPanel 展示取还车门店通用指引。

验证：新增 `versionedRemindersSendOncePerOrderVersionAndKind` 与 `paymentAndRefundSuccessCreateSingleInboxMessages`，`DriverLicenseIntegrationTest` 补资格摘要及门店账号 403 断言；定向 `MessagePushIntegrationTest` 4 项、`DriverLicenseIntegrationTest` 2 项通过；清空 `driveflow_test` 后全量 **147 项通过，0 失败/错误/跳过**；前端 `vue-tsc --noEmit`、ESLint、Vite production build 通过。未做浏览器人工验收。仍缺 A 的订单券接入、A 在续租/改单生效入口调用驾驶资格（续租跨过期重校验）。所有改动、测试命令与缺项见 [C 实施记录](../05-系统测试报告/C-租车升级-C1驾驶资格实施记录.md) 的「C 收尾补齐」一节。

## 2026-12-29 迁移号段纠正

团队划定后续迁移号段：A V16–V19、B V20–V23、C V24–V27、D V28–V31。A 的跟进已合入 main，其订单券迁移按号段使用 `V18__order_coupon.sql`（本地初版曾用 V16）。AI 按号段把已合入 main 的 C 到期提醒迁移从 V16 改名为 `V25__order_reminders.sql`（C 的消息/通知号段），同步修改数据字典与 C 实施记录中的 V16 引用，并在 `CONTRIBUTING.md` 记下号段表。已应用过旧 V16 提醒迁移的本地测试库需重建/修复 Flyway 历史；CI 空库不受影响。与 main（含 A 的订单券联调）合并解决数据字典和过程记录冲突后，在空 `driveflow_test` 库上 Flyway 应用 17 个迁移到 v25，全量 **152 项通过，0 失败/错误/跳过**。

## 2026-12-29 A 订单功能联调

Codex 以 `main e5d19c2` 为基线接入分时日历、免押报价、支付与取消并发保护、订单变更失败回滚、续租资格校验和换车候选。订单用券在本地初版使用 V16，合并时因主分支 V16 已用于提醒而改用 A 预留的 V18，保留成交抵扣，取消前的已占用券按状态返还，结算时核销。

合并前的本地初版在隔离 MySQL 8.4 空库应用 V1–V16。`mvn verify` 的 150 项测试通过，零失败、错误和跳过。前端 `npm run lint` 和 `npm run build` 通过，构建包含 TypeScript 检查。以上为本地自动验证，学生浏览器走查和非作者评审待登记。

## 2026-12-29 夜 自助取还与工单照片缺口

用户给出评审截图，指出：订单级取车指引缺失（门店不能为某单填写具体车位并在付款后向本人开放）、自助还车表单缺停车位输入、工单缺照片上传和还车后未结工单回查入口、租后事项页面未接入工单/交接凭证选择。AI 从最新 main（`ba2ae69`）建 `feat/c-self-service-guide-workorder`，完成 V26 `order_pickup_guide`、`service_request_photo` 与 `SERVICE_REQUEST` 文件用途，`OrderPickupGuides` 读写接口，`/me/files` 用户私有上传与按订单/工单授权回读，服务工单 `photoIds` 校验和前端预览，`TripController`/`TripView` 的还车后只读回查，自助还车停车位输入，`after-rental-targets` 选项接口和租后事项表单下拉；同时修正原 USER 调 `/files` 上传自助交接照片的权限问题。验证：空库 Flyway 18 个迁移到 v26，全量 **154 项通过，0 失败/错误/跳过**；`MultistoreAccessIntegrationTest` 9 项通过；前端 typecheck、ESLint、Vite build 通过。未做浏览器人工验收。

PR 冲突处理：main 在 PR #59/#60 后推进到 `392a502`，与 `web/src/api/order.ts` 的错误文案冲突。合并解决保留双方文案（C 的取车指引错误 + D 的结算差额错误）；同时发现 D 的合并把 C 的 `V25__order_reminders.sql` 回退重命名为 `V16__order_reminders.sql`，与迁移号段表不符，已在合并解决时恢复 V25。合并后空库 18 个迁移到 v26，全量 **155 项通过**，前端 typecheck、ESLint、Vite build 通过。

## 2026-12-30 准驾车型 C2 修复

用户问“为啥驾驶证认证只能 C1，不能 C2 吗”。排查确认认证接口和审核界面早已允许 C2，但 `OrderService`、`OrderChanges`、`BookingPricing`、`PaymentService` 四个调用点写死要求 `"C1"`，导致 C2 审核通过后交车/续租被拒、自动挡也无法享受模拟免押。新增 `DriverLicenseService.requiredClass(gearbox)`，按车辆挡位映射：手动挡 C1、自动挡 C2（C1/C2 均可），四个调用点全部改为读取当前车辆 gearbox；旧三参数 `applyDeposit` 保留 C1 兼容语义。补 C2 资格、报价/首付/交车挡位校验、续租桩测试，前端错误文案和认证提示同步。空库 21 个迁移到 v29，全量 **161 项通过**；定向三类 21 项通过；前端 typecheck、ESLint、Vite build 通过。

## 2026-12-30 CI push check 偶发失败的排查与修复

用户截图显示 PR #68 合并到 main 后 `DriveFlow / check (push)` 失败，但同一提交的 PR check 通过。读取 GitHub Actions job 162951130190 日志：161 项测试只剩 `NewsIntegrationTest.publicVisibilityFollowsExactPublishAndExpiryWindow` 报 Mockito `UnfinishedStubbingException`；同一时刻 `scheduling-1` 线程执行 `OrderExpiry.scan()` 并调用 `Availability.now()/clock.instant()`，与测试第 114 行用 `doReturn(...).when(clock).instant()` 给共享 `Clock` spy 打桩并发，日志中立即出现 `NullPointerException: instant`。这是既有定时任务与测试隔离的竞态，不是 C1/C2 业务断言失败。修复：把 `@EnableScheduling` 从 `OrderExpiry` 移到 `SchedulingConfig`，用 `driveflow.scheduling-enabled` 条件控制（缺省 true，生产不变）；在 `pom.xml` 的 surefire 配置中给自动测试设置 `driveflow.scheduling-enabled=false`，保留 `OrderExpiry`/`OrderReminderJob` Bean 供测试直接调用 `scan()`，只关闭后台调度线程。验证：空库全量 **161 项通过，0 失败 0 错误 0 跳过**，测试日志中无 `scheduling-` 线程活动；定向 News/Order/OrderTimeSlot/MessagePush 31 项通过。

## 2026-12-30 P0：新自然日订单驾驶资格校验补齐

用户给出 P0 卡片“新自然日订单可能跳过驾驶证检查”。排查确认：`OrderService.fulfill` 只在 `startAt != null` 时校验驾驶资格；前端仍提供自然日租，所以新自然日单可创建并在交车时绕过。处理：V27 给 `rental_order` 增加 `license_check_exempt`，迁移只把历史 `start_at IS NULL` 旧单标 TRUE，新单默认 FALSE；交车时除该历史标记外全部统一按准驾车型与有效期校验，时分单付款前置条件不变。新增自然日+时分同用户均被拒、恢复资格后可交车、历史标记旧单查询/列表/交车/还车仍可用等集成测试。空库 22 个迁移到 v29，全量 **163 项通过**；定向四类 **73 项通过**。

## 2026-12-30 业务逻辑扫描后的修复

对最新 main 只读扫描后，逐项修复并补回归断言：

- 门店权限：`SecurityConfig` 的 BRANCH 白名单补 `/admin/self-returns`、`/admin/after-rental-cases`；门店自助复核恢复可用，门店角色隐藏仅总部可用的自助能力开关。
- 资金权限/一致性：`PaymentService.pay` 只允许 USER 本人；退款/解押重试按阶段限定门店（归还后仅还车店，取消/过期取车店，其余状态取还店/总部）并接入幂等键；已成功流水重试返回当前账目；补结算/测试幂等 header。
- 照片授权：`FileStorageService.download` 增加待复核 `self_handover.photo_ids` 的约定还车店读取授权。
- 历史结算：`PaymentService.hasEntries` 只统计 PAY/SUPPLEMENT/REFUND 租金收银流水，CASE_PAY 不再使 legacy_cashier 旧单进入 BALANCE_UNPAID。
- 并发：工单办结先经 `OrderService.lockForServiceRequest` 锁车辆→订单，再锁 `service_request`，与结算锁序一致，避免 ABBA 死锁。
- 服务工单：`forOrder` 对管理员按 `service_request.store_id` 逐条授权（支持改店后的原受理店）；长反馈通知截断至 500 字以内，业务流水保留全文。
- 发票：申请时锁订单，同一订单已有 PENDING/ISSUED 发票时返回 `INVOICE_ALREADY_REQUESTED`；开具决定同样在订单锁内。
- 还车预约：审批时重算当前异地费，变化返回 `FEE_CHANGED`；改店生效同步更新报价快照（门店、异地费、分项、总额、指纹）并递增 order_version。
- 零元首付：100% 抵扣时不再写 amount=0 的 payment_entry，仍冻结押金；`paidAndDeposited` 对零应付订单按押金流水判断。
- 续租：新增 6 参 `routeRenewal` 使用成交快照日价，车辆调价或换车后续租新增段不再按现价。
- 低优先：`couponCode` 空串按未选券处理；历史自然日免付款旧单可读取车指引；会员中心/数据字典统一为“评价成功后按实收发放积分”（未改积分触发点）。
- 本分支合并前 main 已有 PR #76 修复 future `validFrom` 与 MODIFY 延长资格校验，本分支不重复修改。

验证：空 `driveflow_test` 库 23 个迁移到 v30；全量 **173 项通过，0 失败/错误/跳过**（含新增门店可读自助复核/租后列表、管理员不可代付、重复发票断言）。前端 `vue-tsc --noEmit`、ESLint、Vite build 通过。

### 2026-12-30 C 线最终提交测试收口（AI 自检）

以下仅记录 C 测试阶段本次 AI 实际执行与生成的内容，供 B、C、D 各自记录汇总时取用 C 的这一份；**不是 C 学生本人验证、个人贡献、B/D 记录或评审结论**。任务输入为《DriveFlow 系统测试补齐分工》中 C 的交付要求、用户给出的仓库和当前 `main`。本轮没有改业务代码，测试与文档改动位于基于 `765df29ae1a188e7ecab291066f0c575f97d055c`（PR #77）的本地 `test/c-final-acceptance`；尚未推送或创建 PR。

| 阶段与日期 | 责任人 | 工具及版本 | 任务与输入摘要 | 生成内容及文件 | 人工验证方法与结果 | 学生修改 | 关联提交或 PR |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 2026-12-30，C 测试阶段 | C（AI 协助，待 C 本人复核登记） | DeepSeek Harness 桌面版 0.3.0-rc.5（FileVersion 0.3.0-rc.5、ProductVersion 0.3.0.0），模型 `deepseek-flash`；实际执行工具 Temurin JDK 21.0.13、Maven Wrapper 3.9.11、JUnit 5/Mockito 5.17.0、JaCoCo 0.8.14、MySQL 8.0.46、Node.js 24.22.3、ESLint 9.39.5、TypeScript 5.9.3/vue-tsc 3.4.5、Vite 7.3.8、Edge 159.0.4402.78（仅截 JaCoCo HTML） | 按 C 分工核对最终主线：测试策略与环境、C 域安全现场测试、静态检查/覆盖率、P02/P03/P04 归集、P06 归档，不修改业务代码；输入为分工文件、仓库需求/测试计划、已归档历史证据与真机隔离运行结果 | [第五章第 1 节](../05-系统测试报告/第五章第一节-测试策略与环境.md)、[最终提交静态检查与覆盖率](../04-系统实现及部署报告/最终提交静态检查与覆盖率-20261230.md)、[C 最终提交测试收口](../05-系统测试报告/C-最终提交测试收口-20261230.md)；[证据目录](../05-系统测试报告/C-最终提交证据-20261230/)含 regression-summary.json、static-checks.json、jacoco.xml/csv、JaCoCo 截图、security-evidence.json、P04-C 资源曲线、P06 非正式回环汇总；新增 `tests/security/c-final-security-probe.mjs`、`tests/perf/c-p04-resource-chart.py` | **尚未记录学生人工验证。** 本轮仅完成 AI 自动自检：173/173 后端测试通过、纯行覆盖 4,518/4,962=91.05%、ESLint/vue-tsc/Vite 构建退出 0、9/9 现场 HTTP 安全探针通过；未人工浏览器复核、未双人签认。C 本人需读懂并逐项复跑关键命令/核对证据后再确认；不得把本行当作学生签字 | **尚未记录。** 本轮 AI 没有代填学生实际修改、个人贡献或评审；需 C 本人按实际审核/改动补记 | 基线 `765df29`（PR #77）；本地 `test/c-final-acceptance`，待 C 审核；未推送 |

**本轮 AI 发现与处理（只记工具工作）。**

- `-DforkCount=0` 全量运行 173 项通过但不产 JaCoCo 执行数据；改用隔离库重跑 `forkCount=1` 并显式加载 Mockito/JaCoCo agent，执行数据放纯英文临时路径后生成 HTML/XML/CSV。未把第一次运行写成有覆盖率。
- ESLint、vue-tsc 直接跑本机 `node_modules` 可执行文件通过；Vite 在系统 TEMP 清理 esbuild 文件被 Windows 拒绝，改为本进程 `TEMP/TMP` 指向工作区可写目录后原命令构建成功。仓库未配置 Checkstyle，未伪称通过。命令差异和只报告最终结果的边界已写入第四章。
- 安全现场探针仅对新建 `driveflow_c_final` 与最终 JAR 的 `127.0.0.1:18239`，9 条均过：自注册仅 BCrypt 存储、夹带角色被拒、登录/本人/管理员列表脱敏、私有驾驶资格文件跨账号不可读、调店旧令牌 401、门店管理员越权 403/404 及只返回本店、资讯草稿/发布/撤下窗口。证据归档不含 JWT、测试口令或完整摘要；这些是 AI 自动核对，不是人工渗透测试或签字。
- P06 旧 5 GHz 热点双机自动实测按 `57da49a` 归档并注明 B/D 签认为空、不是固定局域网；最终提交仅单机回环做非正式脚本回归（`P06_FORMAL=false`，30/30、P90 68.90 ms），不把它当固定 LAN 验收。最终部署地址/版本本轮未由 A 交付、第二台固定局域网实体机与人工签认均未发生；保留阻塞，未勾选 Issue。
- P02/P03/P04 只做证据归集：C 历史 `eda9b79` 加当时未提交 C 改动的三轮登录和 30 分钟数据，与 A 另一硬件/版本的 100 并发历史数据并列标注；P04-C 资源曲线由 361 个原始监测样本重绘，未伪称最终部署性能复测。

B、D 的测试阶段 AI 使用、人工验证及学生修改由各自本人提交；本段只提交 C 这一份，也不替 B/D 填写签认。

## 2026-12-30 模拟付款渠道与二维码

用户指出付款默认成功并缺少渠道/二维码体验。新增 C 预留 V24 `payment_session` 与 `payment_entry.channel`：`POST /orders/{id}/payment-sessions` 支持 INITIAL/BALANCE、WECHAT/ALIPAY/UNIONPAY，生成 10 分钟有效随机 qrToken 和对应渠道的模拟 payload；再次调用刷新并作废旧 PENDING 会话。`POST /orders/{id}/payments` 可带 `paymentSessionId`+`channel`，服务端在订单锁内校验本人、会话状态、过期、金额、订单版本/账单号及渠道；旧直付调用保持兼容，成功流水记录 channel。前端重写收银台：提供「首付 / 补款」类型选择（按当前可付状态启用）、三渠道选择、统一样式的模拟二维码卡片、实时倒计时、刷新二维码、模拟扫码支付成功；新增自绘 SVG 模拟二维码组件（不退真支付），流水回显渠道，零元首付保留直接确认并冻结押金。

验证：空 `driveflow_test` 库 24 个迁移到 v30；全量 **174 项通过，0 失败/错误/跳过**；新增 `TimedSettlementIntegrationTest.paymentQrSessionsExpireRefreshAndBindChannel` 覆盖刷新作废旧码、旧码不可付、十分钟过期、确认绑定渠道并写 PAID/payment_entry_id；前端 `vue-tsc --noEmit`、ESLint、Vite build 通过。二维码为演示图形，不接真实支付渠道或扫码回调。

## 2026-12-30 提前还车退款

用户要求修改「提前还车不退原租金」并补前端入口。新规则：用户在租时可在订单详情点击「申请提前还车退款」登记，归还后仍可申请；实际归还早于约定时，按成交日价、计价版本、保障方案、门店和异地费，用实际租期重算租金/保障/整备费（自然日至少一日；套餐/券按原绝对抵扣额保留并受实际可折租金封顶；重算更高时封顶原应收）。在租时登记 `EARLY_REFUND_REQUEST` 后，人工归还和自助归还复核通过均通过 `billCutoff` 自动在归还时重算；已归还待结算也可调用 `POST /orders/{id}/early-return-refund` 立即重算。重算只改 `rent_amount` 和冻结账单的 `originalRentAmount/earlyReturnRefund`，不修改成交 `quote_snapshot`；资金仍走结算 `refundOverpaid` 的 `REFUND` 流水，押金解押不变。未申请不自动重算，保留原规则与历史账单。

影响面同步：业务规则、接口清单/规范、数据字典、静态原型 FAQ、用户订单详情价格与账单、订单详情操作事件；新增 `EarlyReturnRefundPanel.vue`，自助还车页与预约提示同步说明。验证：`TimedSettlementIntegrationTest` 新增 2 项覆盖在租申请→归还自动重算→结算退款、归还后申请及重复调用幂等；全量 **176 项通过，0 失败/错误/跳过**；前端 `vue-tsc --noEmit`、ESLint、Vite build 通过。未做浏览器人工走查。

## 2026-12-31 T21 自助还车同一申请并发复核补测

用户要求确认并补齐“同一份自助还车申请被两个管理员并发复核”的缺口。AI 先核对最新 `main 08734d3` 与全部远端分支，确认原有 `upgrade-baseline.mjs` 并发复核的是 12 个不同订单，仓库没有同一申请双管理员同时点“通过”的正式证据。随后在独立 worktree 的 `main` 基线上新增 `D3D4D5IntegrationTest.twoAdminsReviewingTheSameSelfReturnOnlyCreateOneHandover`，以两个不同管理员身份、不同幂等键和 `CyclicBarrier(2)` 同时调用真实服务；另新增 `tests/perf/t21-self-return-review-race.mjs`，在专用隔离库与新测试 JAR 上经真实 HTTP 跑三轮并回查 MySQL。该条只把“并发正确性待复测”改为有自动证据，不是吞吐压测或最终部署/人工签认；驾照和图片使用虚构夹具。工具实测：`D3D4D5IntegrationTest` 7/7 通过，最新 main 全量 29 个类 **198/198 通过**；HTTP 三轮均为 `200 OK` + `409 INVALID_STATE`，每轮 `IN` 交接、批准事件、通知、冻结账单各 1 条、结算 0 条；结果和后续以 [T21 自助还车并发复核补测](../05-系统测试报告/T21-自助还车并发复核补测-20261231.md) 为准。AI 未代签，未声称学生本人现场复核。
