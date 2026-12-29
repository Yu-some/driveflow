# C 租车升级：C1 模拟身份与驾驶资格实施记录（2026-12-29）

[租车功能升级与四人分工](../01-项目开发计划书/租车功能升级与四人分工.md) · [Issue #1](https://github.com/Yu-some/driveflow/issues/1) · [M01](<../04-系统实现及部署报告/M01-账号文件与资讯消息-联调.md>)

本轮按升级分工先落地 C 第一轮 **C1 模拟身份与驾驶资格**，不接真实交管、OCR、短信或支付。测试证件使用明确标注“仅供软件测试”的虚构 PNG 样证和虚构号码。

## 已实现

- 数据库 V3：`driver_license_submission` 保存历次申请、证件正副本文件编号、仅掩码和 HMAC 的证件号/驾驶证号、准驾车型、有效期、审核状态/人/时间/拒绝原因；`driver_license` 保存每人当前有效认证和模拟免押资格。V4 扩展 `file_asset.scope` 增加私有 `LICENSE` 用途。
- `FileStorageService.uploadLicenseDocument` 只允许普通用户上传自己的 LICENSE 文件；`requireOwnLicenseDocument` 校验本人、用途、文件真实存在；`GET /files/{id}` 仅本人、总部可读，其他用户/门店 404，匿名 401；管理员通用 `/files` 不接受 LICENSE。
- `DriverLicenseService`：用户提交虚构姓名、证件号、驾驶证号、C1/C2、有效期、正副本文件；服务端校验格式、到期、本人文件、防重复绑定；提交进入 `PENDING_REVIEW`，换新申请使旧待审 `SUPERSEDED`；总部审核通过/拒绝写 `admin_audit`，拒绝必须原因；通过时写入当前资格与模拟免押资格。
- 资格接口 `eligibility(userId, throughDate, requiredClass)` / `requireEligible` 向 A、D 提供：未提交 `LICENSE_REQUIRED`、过期 `LICENSE_EXPIRED`、车型不符 `LICENSE_CLASS_MISMATCH`、有效 `ELIGIBLE`；C1 可覆盖 C1/C2 自动挡，C2 仅小型自动挡；`depositFreeEligible` 仅作模拟免押依据。本轮未直接修改 A 的下单状态机，后续由 A 在下单与交车前接入。
- API：`GET /me/driver-license`、`POST /me/driver-license/files`、`POST /me/driver-license/submissions`；总部 `GET /admin/driver-license-submissions`、详情、`POST .../{id}/decision`。`/admin/**` 仍只允许总部，门店 token 403；响应/日志不返回原始证件号、驾驶证号或 HMAC。
- 前端：个人资料页增加“驾驶资格认证”面板（状态、到期、模拟免押标记、拒绝原因、虚构证件正副本上传与提交）；总部新增 `/admin/licenses` 审核页（状态筛选、通过/拒绝、可授予模拟免押），菜单仅总部可见。未改 `RegisterView` 和账号列表的证件状态列；注册仍创建普通用户，资格在下单前另行提交。

## C4 异常服务工单（后端先行）

- V5 新增 `service_request` 与 `service_request_event`。在租本人可按故障 FAULT、事故 ACCIDENT、模拟救援 RESCUE、客服 SUPPORT 提交情况/位置说明；受理店固定取提交时订单的约定还车店，后续改店不转移旧请求。总部可全量处理，约定还车店仅本店，取车店、无关店列表为空或直接 404，普通用户不能调管理端。
- `POST /orders/{id}/service-requests`、`GET /orders/{id}/service-requests`（本人/受理店/总部）；`GET /admin/service-requests?status=`、`POST /admin/service-requests/{id}/decision`（ACCEPT→ACCEPTED，CLOSE→CLOSED）。提交/受理/办结均写独立处理记录；幂等键重试不重复请求、事件或通知；受理及办结通过既有订单事件和站内信通知本人，订单主状态保持 RENTING 不变。页面 `TripView` 与完整工单工作台 UI 尚未实现，目前只交付后端 API。

## 验证

- 新增 `DriverLicenseIntegrationTest` 2 项：私有上传四种身份访问、门店/普通用户不能审核、完整提交→总部通过→资格/免押/到期、重复证件 409、他人文件 400、拒绝→重新提交→通过、C2 不可按 C1 出租、过期自动 EXPIRED。
- C1 全量含覆盖率 `mvn -o -q test jacoco:report`：**74 项通过，0 失败 0 错误 0 跳过**；JaCoCo 总行覆盖 **1727/1910=90.4%**；新增 `modules.user.license` 150/160=93.8%，`modules.user.file` 135/152=88.8%。加入 C4 后再跑全量 MySQL 测试：**75 项通过，0 失败/错误/跳过**；新增 `rentingUserCanSubmitServiceRequestsWithStoreScopedHandling` 覆盖幂等、重复键、角色/门店范围、受理办结、事件/通知及主状态不变。
- 前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 均退出 0。
- C2 用车中入口：新增 `GET /orders/{id}/trip` 只读接口，只允许本人在 RENTING 状态查；返回服务端时间、自然日订单截止（归还日次日北京零点，`timeModel=LEGACY_DATE_END`）、剩余/超时秒、预计费用、约定还车店名称电话和未结服务请求。新增 `/portal/trip/:id` `TripView.vue`，含每秒倒计时、门店电话、模拟救援/故障/事故报备表单及处理进度；订单列表 RENTING 行增加“用车服务”入口。当前没有 A 的 startAt/endAt，倒计时为自然日兼容口径，A 接入时分订单后需替换截止字段；审批/付款/续租/退款版本化提醒尚未接 A/D 事件。
- 前端本轮最终再次通过 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite build；C4 行程/工单接口由 `MultistoreAccessIntegrationTest` 第 5 项真实 MockMvc 回归，5 项全部通过。未再跑一次全量 MySQL 测试，但 C4 后端及 Trip 改动与上一轮全量 75 项相比仅新增 TripController 与页面，无共享旧逻辑改写。
- C4 管理端页面：新增 `/admin/service-requests` 工单工作台，按待受理/处理中/已办结筛选、查看处理进度、填反馈受理或办结；总部看全部、门店仅本店。菜单与路由对门店放行，运营角色仍由后端二次校验。前端类型检查、ESLint、Vite build 通过。
- C5 后端：V6 新增 `vehicle_favorite`、`order_review`、`loyalty_point_entry`；`/me/favorites` 增删查、已结算本人订单 `POST /orders/{id}/review`（每单一次、1～5 星）、公开车辆评价分页、`/me/points`。评价成功按订单实收向下取整元发放积分（order_id 唯一幂等），也可由 D 结算后调用 `awardSettlement`。已在 `MultistoreAccessIntegrationTest` 增加真实 HTTP 回归：租期中/他人评价被拒、重复评价 409、评价后积分等于实收取整、重复 `awardSettlement` 不重复积分、车辆评价总数、收藏幂等/跨账号隔离/取消；并修复公开评价分页 `JdbcClient` 位置参数与命名参数混用问题。定向该测试类 **6 项通过**，全量此前 **75 项通过**（新增断言不改旧用例）。优惠券/券包（需与 B 对接）及 C5 前端页面尚未实现。
- 未实现/待后续轮次：C2 版本化通知/续租改约提醒（需 A/D 新变更/付款接口）、C3 自助取还用户端与 D 的提交/复核对接、C5 优惠券与前端及后端独立测试，以及资格门禁接入 A 的下单/交车和 D 的支付押金。当前完成 C1 前后端、C2 行程只读与用户操作页、C4 前后端基本流程、C5 后端与 V6 迁移验证，不能标成全部升级任务完成。
