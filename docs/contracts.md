# 03　接口、数据与模块交接

本页是首轮联调契约。实现阶段由后端导出 OpenAPI，字段变更在同一 PR 更新示例、类型和测试，由使用方评审。模块之间走 Java 服务接口，避免在多个模块各自修改同一张表。

## 开发基线

| 项目 | 组内决定 |
| --- | --- |
| 服务端 | Java 17、Maven Wrapper、Spring Boot 3、Spring Security、MyBatis-Plus、Flowable 7，按业务分包 |
| 前端 | Node.js 22、npm、Vue 3、TypeScript、Vite、Vue Router、Pinia、Element Plus、ECharts。一个应用，用户与后台分路由布局 |
| 持久化 | MySQL 8.4、InnoDB、utf8mb4、Flyway 版本迁移。图片放受控挂载目录，数据库仅存文件元数据 |
| 部署 | 开发时 web 5173 代理到 server 8080，数据库 3306 限本机。交付时 Nginx 同源代理 API 和 WebSocket，Compose 启动 |
| 版本锁定 | A 与 C 先跑通空库迁移和最小审批流程，再在 pom.xml 及 package-lock.json 锁定具体版本。当前版本为选型目标，尚未做兼容性验证 |

计划目录为 `server/`、`web/`、`deploy/`、`tests/perf/`、`docs/`。新增模块时再创建对应目录。前端统一使用同一个请求客户端及错误提示组件，后端按模块划分 controller、service、mapper 和 DTO。时间测试用可注入的 Clock。

## HTTP 约定

- 根路径 `/api/v1`，JSON 字段 lowerCamelCase，路径复数名词。管理操作统一在 `/admin` 下。角色 USER、ADMIN，主体和数据范围从服务端身份获得。
- JWT 访问令牌有效期 30 分钟，前端仅在内存保存，通过 Authorization Bearer 发送。刷新页面需重新登录。退出或停用时递增账号 tokenVersion，服务端逐次核验账号状态和版本，使该账号旧会话全部失效。密码用 BCrypt，密钥从环境注入。
- 主键对外用字符串，日期用 YYYY-MM-DD，时刻用带偏移的 ISO 8601，金额用两位小数字符串。分页 page 从 1 开始，size 默认 20、最大 100，返回 items、page、size、total，排序字段白名单。
- 成功用 200 或创建时 201，响应含 code、message、data、requestId。400 参数错误，401 未登录，403 角色不允许，404 不存在或访问他人私有资源，409 业务冲突，500 隐藏内部异常。客户端按业务码处理。
- 创建订单、审批、取消、交车、还车和结算带 `Idempotency-Key`，每次新意图生成一个 UUID，网络重试复用。按操作者、方法、路径及键唯一，保存请求摘要和结果引用。不同内容复用同键报 KEY_REUSED，重放前复核权限。

## 接口分配

表内路径省略根路径。GET 列表支持分页，PATCH 仅允许声明过的字段。

| 负责人 | 方法与路径 | 交接内容 |
| --- | --- | --- |
| A | POST /auth/register、/auth/login、/auth/logout，GET/PATCH /me | 登录返回 accessToken、expiresAt、user，角色不可自改 |
| A | GET /admin/users，PATCH /admin/users/{id}，POST /files，GET /files/{id} | 用户维护与上传凭证，上传限管理员。文件读取核验所属订单或公开车辆范围 |
| B | GET /vehicles、/vehicles/{id}、/vehicles/{id}/calendar | brand、model、minPrice、maxPrice、startDate、endDate。仅返回可用性，不泄露占用人 |
| B | POST /quotes，GET /news、/news/{id} | 试算明细与可见资讯 |
| B | GET/POST /admin/vehicles、/admin/news，PATCH 对应 /{id}，GET/PUT /admin/pricing-rules | 维护车辆与内容、发布价格版本，撤下通过状态变更实现 |
| C | POST /orders，GET /orders、/orders/{id}，POST /orders/{id}/cancel | 本人订单，提交参数见下方，取消传 reason |
| C | GET /admin/orders、/admin/orders/{id}、/admin/tasks、/admin/orders/{id}/process，POST /admin/orders/{id}/decision、/admin/orders/{id}/cancel | 管理查询、流程轨迹、审批与取消。decision 为 APPROVE 或 REJECT，驳回必须有 reason |
| D | POST /admin/orders/{id}/checkout、/return、/settle（均接在订单 ID 后） | 出还车传 mileageKm、condition、photoIds，结算读取冻结金额，拒绝客户端指定金额 |
| D | GET /orders/{id}/events、/admin/orders/{id}/events，GET /messages，PATCH /messages/{id} | 脱敏事件、后台事件、本人消息和已读状态 |
| D | GET /admin/statistics | startDate、endDate，返回 revenueByDay、utilization、popularModels 和统计截止时间 |

### 统一联调样例

固定测试时钟为 2027-01-01。POST /quotes 传入下面的对象，POST /orders 增加响应中的 quoteFingerprint 字段。指纹字符串仅作示意。

```json
{
  "vehicleId": "101",
  "startDate": "2027-01-04",
  "endDate": "2027-01-11"
}
```

```json
{
  "code": "OK",
  "message": "试算成功",
  "requestId": "demo-01",
  "data": {
    "ruleVersion": "3",
    "quoteFingerprint": "demo-v3",
    "dailyAmounts": ["300.00", "300.00", "300.00", "300.00", "300.00", "360.00", "360.00"],
    "subtotal": "2220.00",
    "discount": "222.00",
    "total": "1998.00"
  }
}
```

下单成功返回 id、orderNo、status、total。报价变化返回 PRICE_CHANGED 和新报价，需重新确认并换键。车辆冲突返回 VEHICLE_UNAVAILABLE，状态冲突返回 INVALID_STATE。联调使用虚构数据，禁止用客户端金额直接落账。

## 数据归属与事务

| 主责 | 核心表 | 不可破坏的约束 |
| --- | --- | --- |
| A | user_account、file_asset、admin_audit、idempotency_record | 用户名唯一，文件随机命名，上传校验实际类型、大小上限 5 MiB，仅 JPEG/PNG。审计不记密码、令牌及凭据 |
| B | vehicle、vehicle_status_history、vehicle_image、pricing_version、news | 车牌唯一，状态区间可追溯，价格版本不可覆盖，历史订单不级联删除 |
| C | rental_order、Flowable 引擎表 | 订单号及流程实例关联唯一，按车辆、状态、起止日期索引，按用户和创建时间索引。引擎表仅通过引擎 API 操作 |
| D | handover、settlement、order_event、notification | 每单每类交接唯一、每单最多一次入账、事件按 (order_id, seq) 唯一、消息按收件人和事件去重 |

- B 提供车辆锁定读取和报价服务，C 提供批量可用性及订单状态迁移，D 提供交接校验、事件追加和消息写入。A 提供鉴权、请求标识和幂等支持。
- 写操作使用同一数据源和 Spring 事务。先按主键锁车辆，再以当前读重查有效订单及状态，校验在售与报价版本，之后执行订单迁移、流程操作、事件和消息写入。价格版本发布要与提交时读取当前版本的锁协调。发生异常全部回滚，不能先查空闲再无锁写入。
- 事务提交后再推送消息，站内信为准。推送只作刷新提示，认证连接不得把令牌放 URL。断线或未启用推送时每 5 秒拉取，恢复时补查未读。
- SQL 使用 snake_case，金额 DECIMAL(12,2)，时间按 UTC 保存并统一转换。迁移脚本用 `V时间戳__简要描述.sql`，已合并脚本不可改写。开发样例与正式迁移分开，禁止上传数据库备份。
