# C 多门店权限、消息与独立会话验收（2026-12-29）

[Issue #1](https://github.com/Yu-some/driveflow/issues/1) · [下一轮分工](../../BACKLOG.md#下一轮代码分工) · [需求验证矩阵](需求验证矩阵.md#跨店权限迁移与恢复) · [M01 联调记录](../04-系统实现及部署报告/M01-账号文件与资讯消息-联调.md) · [性能脚本说明](../../tests/perf/README.md#c-线容量登录持续运行与图片上传)

以 `origin/main` 的 `c3f1c5f`（已含 PR #26 多门店迁移和 PR #27 分工契约）为基线，C 在本地分支 `feat/1-c-multistore-next` 补多门店权限、令牌失效、审批通知和独立会话交付。以下是 **AI 自动实测**，不是学生人工复核、B 的非作者评审或最终发布验收；未运行 P08/P10 完整业务负载，也未把 P06 从同机预演改成独立 LAN 验收。

## 交付与代码改动

- `file` 访问边界：`FileStorageService.download` 继续允许总部 ADMIN 读取全部私有凭证；门店 ADMIN 只有在订单取车店或当前约定还车店范围内才可读取已关联的交接凭证。门店上传者仍可在文件**尚未关联**时预览自己的 HANDOVER 文件；一旦 HQ 把它关联到其他门店订单，上传者不再能以“上传者”身份绕过订单门店范围，提交给其他门店的凭证只能由该订单取车店/还车店、所属用户和总部读取。
- `security/store` 授权纵深：`StoreController.assign` 与 `review` 进入业务方法后仍先核验操作者是总部管理员（`ADMIN` 且 `storeId == null`）。HTTP 路由层原本已拒绝门店 token 调 `/admin/store-managers` 或 `/admin/transfers/{id}/decision`；现在直接调用服务/控制器也返回 403，避免将来路由调整后出现越权。 headquarters 正常调店、解绑、审批调度路径均通过回归。
- 没有修改 V2 表结构、文件上传返回体、订单状态机、既有 NFR09/NFR19/NFR23/P06 脚本契约。此前 P06 的 30×5 MiB PNG/JPEG 真实样本与上传回读脚本仍是 C 提供的文件样本，见 [C 性能验收](C-账号文件消息性能验收.md#nfr25--p06-图片上传与回读完整本地预演未过独立-lan)；本轮没有重复跑 30 分钟 NFR23 或 P06 上传。

## 多门店权限与令牌回归（T11 / T15 / NFR41）

新增 [MultistoreAccessIntegrationTest](../../server/src/test/java/com/driveflow/security/MultistoreAccessIntegrationTest.java)：隔离 `driveflow_test`（Flyway V2），真实密码摘要、真实签名 JWT 经完整 Spring Security 链，全部 HTTP 请求记录实际状态码。夹具取车店为门店 1、约定接收店为门店 2、无关店为门店 3，使用各自 ADMIN 账号。

| 检查 | 实际结果 |
| --- | --- |
| 总部给普通用户分配门店 | 原 USER 令牌下一步 `/me` 返回 401；新登录 role=ADMIN、storeId=1，可调 `/admin/network` 但只返回本店 1 条，且 `/admin/users` 返回 403 |
| 缺少 storeId / 显式 null | `{"userId":...}` 返回 400 且门店不变；显式 `"storeId":null` 解绑成功 |
| 调店 | 门店 1 token 在调到门店 2 后返回 401；新登录 storeId=2，网络统计只返回门店 2 |
| 解绑 | 门店 2 token 返回 401；新登录恢复 USER、storeId=null，访问 `/admin/network`、`/admin/orders` 均 403 |
| 总部账号不可经门店分配变权 | 目标为总部账号返回 409 `INVALID_ACCOUNT`，其 role/storeId/token_version 未改变 |
| 审计 | 三次成功分配/调店/解绑产生 3 条 `STORE_MANAGER`，摘要未含密码或 Bearer；门店 token 直接调用 `stores.assign` 被业务层 403 |
| 订单/事件/流程可见范围 | 总部、取车店、约定还车店可取到 200；无关店 GET 订单、事件、流程均 404，订单列表不含该单，响应不含订单号等业务字段；普通其他用户 404 |
| 租车审批 | 约定还车店、无关店、普通用户发 decision 均 403，订单仍 PENDING；订单事件仅 SUBMIT 一条；取车店通过后为 APPROVED |
| 出车 | 还车店/无关店 POST checkout 均 403；取车店上传自己 HANDOVER 文件并 POST checkout 成功，状态 RENTING，`handover_photo` 已写入 |
| 还车与结算 | 取车店（非约定还车店）、无关店 POST return 均 403；约定还车店 return 成功为 RETURNED；取车店/无关店 settle 403；约定还车店 settle 成功 SETTLED |
| 私有凭证读取 | 关联后所属用户、取车店、约定还车店、总部 GET 文件均 200；无关店、其他普通用户 404；匿名 401 |
| 上传者边界 | 无关店上传者在本文件未关联时可预览 200；总部把该文件作为另一门店订单的出车凭证关联后，该上传者 GET 立即 404，而订单所属用户、取车店、还车店、总部仍 200 |
| 人工调度审核 | 门店 token HTTP 调 `/admin/transfers/{id}/decision` 403；直接调用 `stores.review` 也 403，调拨仍 PENDING；总部审批成功为 COMPLETED，车辆当前位置更新到目标门店 |

表中每个 403/404/401 均由响应断言确认；不允许的门店/普通用户操作后核对订单状态、事件和调拨状态未变。门店管理员角色仍使用 `UserView.role="ADMIN"` + `storeId` 表示，Spring Security 动态赋予 `ROLE_BRANCH`；测试全部用实际签发的 JWT，而不是用 Mock 伪造 `ROLE_ADMIN` 绕过过滤器。

## 审批通知、失败隔离与离线补读（T06 / NFR02）

扩展 [MessagePushIntegrationTest](../../server/src/test/java/com/driveflow/modules/message/MessagePushIntegrationTest.java)：取车店管理员（门店 1）持真实数据库身份，对三张独立订单分别审批通过、拒绝、断线期间拒绝。实际 WebSocket 刷新提示在事务提交后到达，HTTP 读回的消息正文由数据库唯一记录提供。

- 审批**通过**：从提交 `orders.decide` 到真实 WebSocket 收到 `INBOX_CHANGED` 在本轮全量运行观察 **54 ms**（其他重复运行 39～67 ms），小于 10 秒；用户未读恰好 1 条，正文含订单号和“已通过”。
- 审批**拒绝**：同样链路观察 **61 ms**（其他运行 44～99 ms），小于 10 秒；未读变为 2 条，最新正文含订单号、“已拒绝”和拒绝原因“驾驶证已过期”。
- 同一审批键同内容重试：通过与拒绝各重试一次，均返回原订单结果、无新增事件/消息/刷新提示，未读总数不增加；订单仅各有一条 APPROVE 或 REJECT 消息。
- **断线补读**：关闭 WebSocket 后第三张订单被拒绝，通知仍落库；重新登录连接收到 READY 后 HTTP 查未读恰好 3 条、订单号/原因完整、每单只有 1 条拒绝通知，无重复推送或重复文案。
- 既有同测试中的事务回滚无消息/无提示、提交后才推送、重复写同事件去重、通过场景仍全部保留并通过。

计时是同一测试 JVM 内从服务调用前到客户端 WebSocket 收包的本地观测，受调度影响有波动；没有把它冒充跨机网络前端可见时延。前端 5 秒轮询兜底与断线重连逻辑仍见 M01/M04 旧记录，本轮未重跑浏览器。

## P08/P10 独立会话与 P06 文件样本

- `tests/perf/c-common.mjs` 新增 `openIndependentSessions(accounts,{concurrency})`：每个账号仅登录一次，校验 HTTP 200/OK、用户名、期望角色/门店、JWT `sub` 与字符串用户 ID，并确保用户 ID、规范化令牌哈希互不重复；返回值含原始令牌，只在调用方内存中使用，禁止写入报告或日志。
- 新增 CLI `tests/perf/c-session-pool.mjs`：从隔离库选取 `role='USER' AND status='ACTIVE' AND store_id IS NULL` 的 `PERF_USER_PREFIX` 数字账号（A 快照用 `PERF_USER_PREFIX=perfuser`），默认 200 个，每人一次登录建立独立会话，再用各自令牌 GET `/orders?size=1&page=1` 验证会话真正可用。脱敏汇总见 [session-pool-summary.json](C-多门店证据-20261229/session-pool-summary.json)。
- 实际冒烟：在已从 V1 升至 V2 的 `driveflow_perf_a`（A 的 9,999 个 `perfuser…` 账号、10,000 用户快照）上，`PERF_SESSION_USERS=200`：**200/200** 会话建立、**200** 个唯一用户 ID、**200** 个唯一令牌哈希、全部 USER 且无门店范围，身份探测 **200/200** 成功；20 并发登录总耗时 2,135.22 ms，探测总耗时 920.01 ms，原始令牌未落盘。该结果只证明 P08/P10 可复用的独立会话池，不代替 A 牵头的业务负载、库存/占位断言。
- 截至本轮，P06 文件样本由 `tests/perf/c-fixtures.mjs` 构造的 30 个精确 5,242,880 字节有效 PNG/JPEG 提供，当时的 `c-upload.mjs` 覆盖管理员上传、车图匿名回读、交接所属用户回读和 401/404。正式 P06 仍缺固定局域网第二台设备，也仍待 B、D 的正式人工确认；不因本轮权限回归而关闭。2026-12-30 起该脚本已改为电脑 B 纯 HTTP 版本（管理员回读交接照片、不访问 MySQL），操作见 [P06 双机实测操作单](P06-双机实测操作单.md)。

## 回归、覆盖率与边界

- 最终全量 `mvn -o -q test jacoco:report`（隔离 MySQL `driveflow_test`，`RUN_MYSQL_TESTS=true`）：**68 项通过，0 失败，0 错误，0 跳过**（基线 64 项 + 新增 `MultistoreAccessIntegrationTest` 3 项 + 消息测试新增 1 项）。JaCoCo 行覆盖 **1,499 / 1,679 = 89.3%**；C 相关的 `common` 102/111=91.9%、`modules.user.*` 278/298=93.3%、`modules.message` 101/127=79.5%；本轮涉及 `modules.store` 46/89=51.7%，其余门店/UI 分支由 A/B/D 后续回归补充。汇总见 [regression-summary.json](C-多门店证据-20261229/regression-summary.json)。
- `node --check tests/perf/c-common.mjs tests/perf/c-session-pool.mjs tests/perf/c-login.mjs` 均通过；临时测试上传的 `target/multistore-test-files` 清理后为空。原始 JUnit/HTML 报告、`server/target/perf-c/c-session-pool-…` 保留本地不提交；归档 JSON 与文档不含令牌、口令、手机号或真实身份。
- 本轮没有重跑 P08 的 200 人抢位、P10 的 100 并发 30 分钟、NFR25 正式 LAN，也没有替 A/D/B 补库存、时段、金额或前端断言；P08/P10 的最终时延、资源、占位/库存结论仍以各自牵头脚本在统一快照上的实测为准。C 交付的是独立会话、权限/消息回归和可复用文件样本。
- 以上改动位于本地 `feat/1-c-multistore-next`，尚未提交、未推送。学生人工复核、B 对 C 的非作者评审、Issue 验收框均未代填。
