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
- C5 后端：V6 新增 `vehicle_favorite`、`order_review`、`loyalty_point_entry`；`/me/favorites` 增删查、已结算本人订单 `POST /orders/{id}/review`（每单一次、1～5 星）、公开车辆评价分页、`/me/points`。评价成功按订单实收向下取整元发放积分（order_id 唯一幂等），也可由 D 结算后调用 `awardSettlement`。已在 `MultistoreAccessIntegrationTest` 增加真实 HTTP 回归：租期中/他人评价被拒、重复评价 409、评价后积分等于实收取整、重复 `awardSettlement` 不重复积分、车辆评价总数、收藏幂等/跨账号隔离/取消；并修复公开评价分页 `JdbcClient` 位置参数与命名参数混用问题。定向该测试类 **6 项通过**。本轮又补了本人评价只读接口 `GET /me/reviews`（仅 USER 本人，按 id 倒序），供订单详情回显已评价状态并让会员中心区分待评价订单；C5 回归补充「本人能看到 1 条评价、他人列表为空、门店账号 403」断言，定向 **6 项通过**，结果见「本轮验证」。
- C5 前端：新增 `web/src/api/member.ts`（收藏、积分、我的评价、订单评价、车辆评价分页及错误文案）。`MemberCenterView.vue` 挂在 `/portal/member`，含积分余额/收藏/待评价/已评价概览与「积分明细、我的收藏、订单评价、我的券包」四个页签；积分按流水列出订单与时间，待评价取自全部 `SETTLED` 订单减去本人已评价订单，已评价可回看星级、内容与订单。`AppLayout.vue` 个人菜单加入「会员中心」，`ProfileView.vue` 加入入口卡片；非 USER 角色进入会员中心只看到说明，不调用会员接口。
- C5 收藏同步：`PortalHome.vue` 去掉 `sessionStorage` 本地收藏，改为登录后从 `GET /me/favorites` 读取、点击爱心调用 `PUT/DELETE /me/favorites/{vehicleId}` 后更新列表；跨会话/换设备以服务端记录为准，「仅看收藏」筛选沿用同一份服务端收藏。仅 USER 显示收藏操作；管理员仍可浏览车辆但不能收藏（后端本来也只有 USER 可用）。收藏失败时保留原有状态并显示错误。
- C5 订单评价：新增 `OrderReviewPanel.vue` 并接入 `OrderDetail.vue`，仅本人、门店管理端为 false、订单为 `SETTLED` 且角色 USER 时展示。已评价显示只读星级、内容、时间；未评价显示 1～5 星选择与最多 500 字输入，提交调用 `POST /orders/{id}/review`，处理中禁用并展示 `ALREADY_REVIEWED`、`REVIEW_NOT_ALLOWED`、`INVALID_REVIEW` 等错误，成功后立即切换为已评价视图。`BookingView.vue` 增加「用户评价」公开列表，按 5 条分页展示星级、内容、时间，不展示用户编号。
- 券包（上一轮占位，已由下方「C5 用户券包与持券资格」补齐）：上一轮会员中心只保留「我的券包」页签并提示需与 B 的优惠规则、券资格接口对接，当时未开放，不展示或发放虚构优惠券。
- 本轮验证：前端 `vue-tsc --noEmit` 退出 0、`eslint src --max-warnings 0` 退出 0、Vite production build 退出 0（构建产物包含 `MemberCenterView` 分包）。后端 `MultistoreAccessIntegrationTest` 定向 **6 项通过**；随后在隔离 `driveflow_test` 上跑全量 MySQL 测试（`RUN_MYSQL_TESTS=true`）：18 个测试类 **89 项通过，0 失败 0 错误 0 跳过**。未进行浏览器人工验收，券包与跨模块资格门禁仍未完成。
- 合并 origin/main（a4e44a7，含 A 的 V8/V9 改单续租换车与 B 的 V7 车辆属性/保障报价）时，解决了实施记录、`OrderDetail.vue`、`BookingView.vue` 三处冲突：记录保留本轮最新版本；`OrderDetail.vue` 同时保留 `OrderReviewPanel` 与 `OrderChangePanel`；`BookingView.vue` 同时保留分时 payload 与本轮评价区。合并后 `vue-tsc --noEmit`、ESLint、Vite production build 再次通过；隔离 `driveflow_test` 全量 **20 个测试类 112 项通过，0 失败 0 错误 0 跳过**。
- 未实现/待后续轮次（上一轮记录）：C2 版本化通知/续租改约提醒（需 A/D 新变更/付款接口）、C3 自助取还用户端与 D 的提交/复核对接、A 的订单选券占用/核销/取消返还接入（C 侧用户券包和 eligibleCouponCodes 已提供，见下文），以及资格门禁接入 A 的下单/交车和 D 的支付押金。当前完成 C1 前后端、C2 行程只读与用户操作页、C4 前后端基本流程、C5 积分/收藏/评价的前后端及 C5 用户券包 C 侧，不能标成全部升级任务完成。

## C5 用户券包与持券资格（C 侧，基于 main 5eb51f2）

B 的 PR #50 已合入 V12 优惠规则、`GET /promotions` 与 `PromotionPricing`。按 B 的交接，C 本轮补用户券包与持券资格；A 仍需在订单事务接入 `PromotionPricing` 以及占用、核销、返还。

- V14 `V14__user_coupon_wallet.sql` 新增 `user_coupon`：`user_id+coupon_rule_id` 唯一（每人每种规则限领一张）、`order_id` 唯一（一笔订单至多一张券），`status` 为 `AVAILABLE`/`HELD`/`USED`，记录 `claimed_at`/`held_at`/`used_at`。
- 新增 `CouponWalletService`：`myCoupons`、`claim`、`eligibleCouponCodes(long userId)`/`(UserView)`、`hold(long userId, long orderId, code)`、`redeem(orderId)`、`release(orderId)`。`hold` 在同一事务内校验订单归属、`FOR UPDATE` 锁用户券并占用；同单重放幂等，其他订单占用返回 409 `COUPON_NOT_AVAILABLE`；`release` 只返还仍为 `HELD` 的券，`redeem` 后 `USED` 不返还。B 的 `PromotionPricing.apply` 继续负责门槛、有效期、套餐/长租折扣叠加及最终报价指纹。
- 新增 `CouponController`：`GET /api/v1/me/coupons`、`POST /api/v1/me/coupons/{code}/claim`；仅角色 USER 本人，管理员调用 403；按 B 启用规则领取，重复领取 409 `ALREADY_CLAIMED`，未知规则 404，停用/过期拒绝领取。
- 前端 `web/src/api/member.ts` 新增 `UserCoupon`、`listMyCoupons`、`claimCoupon` 和券错误文案；`MemberCenterView.vue` 的「我的券包」页签由占位改为真实功能：显示我的券包（可使用/订单占用中/已使用/已过期/已停用/未生效、门槛、有效期、关联订单）与 B 的 `GET /promotions` 可领取规则，支持领取后即时刷新；页面明确说明订单选券入口待 A 接入。
- 交接文档 `docs/03-设计规格说明书/接口/C5-用户券包与订单用券交接.md` 记录 A 的报价、下单 hold、取消/拒绝/过期 release、结算 redeem 顺序和错误边界；同步更新接口清单与数据字典。
- 验证：`MultistoreAccessIntegrationTest` 新增 `couponWalletClaimsAreOwnerScopedAndOrderLifecycleHoldsThenReturnsOrRedeems`，定向 **7 项通过**；在空 `driveflow_test` 库上全量测试 **144 项通过，0 失败 0 错误 0 跳过**，Flyway 从空库一次应用 V1–V14 共 14 个迁移到 v14；前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 退出 0。未做浏览器人工验收；A 的订单选券/占用/核销/返还及改单续租中的券处理尚未接入，C 侧交付不能标成 C5 全链路完成。

## C 收尾补齐（C1/C2/C3，2026-12-29 晚）

- C1 账号列表资格摘要：新增 `GET /api/v1/admin/driver-license-statuses?userIds=...` 和 `DriverLicenseData.UserLicenseBrief`（userId、status、eligibleNow、depositFreeEligible、validUntil），仅总部 ADMIN 可读，不返回证件号码和文件；`UsersView.vue` 增加「驾驶资格」列（未提交/审核中/已认证/已拒绝/已过期、有效期和 30 天内到期提示）；`RegisterView.vue` 补充虚构测试样证提示。
- C2 版本化到期提醒：`V25__order_reminders.sql`（按迁移号段表，V16–V19 留给 A、V20–V23 B、V24–V27 C，本消息迁移使用 C 的 V25 号段）新增 `order_reminder`，以（order_id、order_version、kind）唯一去重；`OrderReminderService.remindDue(orderId)` 在租单距约定归还不足 24 小时发 `REMINDER_DUE_SOON`，超过约定时刻发 `REMINDER_OVERDUE`，事件和站内信在同一事务内写入；`OrderReminderJob` 每 60 秒扫描 RENTING 订单（首次延迟 5 分钟，避免测试启动时插入事件）。续租/改单生效使 `order_version` 递增后按新截止重新判断，状态非 RENTING 不发。
- C2 付款/退款提醒：`PaymentService.pay` 的首付/补款成功、`retry` 的退款/解冻重试成功、`refundOnClosed` 的退款/解冻，以及实际被 `OrderService` 调用的 `OrderPaymentPort.refundOnClosed` 都会在付款事务内写 `PAYMENT_SUCCESS` / `REFUND_SUCCESS` / `DEPOSIT_RELEASED` 事件与本人站内信；重复付款、重复取消或已处理的重试不重复产生。`OrderDetail.vue` 补充对应时间线中文标签和说明。
- C2 行程页：`TripView.vue` 按 `timeModel` 区分时刻订单与自然日订单的截止口径（不再把时分单写成自然日单），显示还车门店地址、通用取还指引、电话，并增加第三方地图导航链接和前往订单详情办理续租/改约/还车预约的入口；续租、改约仍调用 A 的订单变更与还车预约服务。
- C3 取还指引：`OrderAfterSalesPanel.vue` 在订单的自助服务区显示当前取车店与还车店的通用 `directions`。
- 本轮验证：新增 `MessagePushIntegrationTest.versionedRemindersSendOncePerOrderVersionAndKind` 与 `paymentAndRefundSuccessCreateSingleInboxMessages`，`DriverLicenseIntegrationTest` 补账号资格摘要与门店账号 403 断言；定向 `MessagePushIntegrationTest` **4 项通过**、`DriverLicenseIntegrationTest` **2 项通过**。在空 `driveflow_test` 库上全量 **147 项通过，0 失败 0 错误 0 跳过**，Flyway 本分支的 16 个迁移（最高版本 V25）一次应用到 v25；前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 退出 0。未做浏览器人工验收。
- 合并 main（含 A 的订单券 V18 与 `OrderService` 联调）后，在空 `driveflow_test` 库 Flyway 应用 17 个迁移到 v25（V1–V15、V18、V25），全量 **152 项通过，0 失败 0 错误 0 跳过**；V16 提醒号段已让出，未与 A 的 V18 冲突。
- 合并后状态：A 的 PR #57 已把订单券接入（`OrderService` 报价/下单使用 `PromotionPricing.applyCoupon` 与 `eligibleCouponCodes`，`hold`/`redeem`/`release` 随订单事务），并在 `OrderChanges` 加入续租/改单的 `DriverLicenseService.eligibility` 校验；C5 订单用券与 C1 续租资格重校验的代码联调已进入 main。仍待团队记录浏览器人工走查、非作者评审和真实并发补退验收。

## 自助取还与工单/租后缺口补齐（2026-12-29 夜）

- V26 `V26__pickup_guide_and_service_photos.sql`（C 预留号段）新增 `order_pickup_guide`、`service_request_photo`，并扩展 `file_asset.scope` 增加 `SERVICE_REQUEST`。
- 订单级取车指引：`OrderPickupGuides` 新增 `GET /orders/{id}/pickup-instructions` 与 `PATCH /admin/orders/{id}/pickup-instructions`。仅取车店或总部可在 `PENDING`/`APPROVED` 阶段填写具体车位（1～120 字，必填）和操作说明（≤500 字）；本人仅在付款成功后（旧自然日无收银台流水单在审核通过后）可读，未付款返回 403 `PICKUP_GUIDE_LOCKED`。返回门店被拒绝、无关门店按不可见处理。
- 文件上传：新增 `POST /api/v1/me/files`（仅 USER，scope 限 `HANDOVER`/`SERVICE_REQUEST`）；`FileStorageService.uploadUserPhoto` 与 `requireServiceRequestPhoto` 校验用途、上传者和真实文件；`GET /files/{id}` 现在允许上传者预览自己的私有草稿，并按订单/工单授权门店读取。同时修复原来自助取还前端以 USER 调 `/files` 上传 HANDOVER 被 403 拦截的问题（前端改用 `uploadUserImage`）。
- 服务工单：`RequestInput`/`View` 增加 `photoIds`，`POST /orders/{id}/service-requests` 接受最多 6 张本人 `SERVICE_REQUEST` 私有照片并写入 `service_request_photo`；`TripView` 增加照片上传、预览和工单照片展示；`ServiceRequestsView` 的门店/总部工单卡片也显示照片。
- 还车后回查：`TripController.trip` 允许本人对 `RETURNED`/`SETTLED` 只读访问，`TripView` 对非 `RENTING` 订单隐藏新工单表单并显示未结工单数；订单列表 `RETURNED`/`SETTLED` 行新增「服务工单」入口。
- 自助还车停车位：`OrderAfterSalesPanel` 的停车位输入改为取车和还车都显示。
- 租后事项管理页面：新增 `GET /admin/orders/{id}/after-rental-targets`（约定还车店或总部）返回可关联的 handovers 和 serviceRequests；`OrderAfterSalesPanel` 的登记租后事项表单增加两个下拉选择并提交 `handoverId`、`serviceRequestId`，列表回显关联编号。
- 文档：同步更新接口清单、数据字典和需求验证矩阵 T20/T21 证据行。
- 验证：`MultistoreAccessIntegrationTest` 新增 `pickupGuideIsOrderScopedAndOpensOnlyAfterPayment` 与 `serviceRequestPhotosStayAuthorizedAndReturnedOrdersRemainReadable`（含 after-rental-targets 选项），全类 **9 项通过**；空 `driveflow_test` 库全量 **154 项通过，0 失败 0 错误 0 跳过**，Flyway 共 18 个迁移应用到 v26；前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 退出 0。未做浏览器人工验收。
- 合并 main（`392a502`，含 D 的结算超付退款补齐）时解决 `web/src/api/order.ts` 错误文案冲突（保留取车指引与结算差额提示）；D 的合并曾把 C 的 V25 提醒迁移名回退为 V16，合并解决时恢复 `V25__order_reminders.sql`，未与 A 的 V18 冲突。合并后在空库应用 18 个迁移到 v26，全量 **155 项通过，0 失败 0 错误 0 跳过**；前端 typecheck、ESLint、Vite build 通过。

## 准驾车型按车辆挡位校验（2026-12-30）

- 现象：认证页可以选择 C2，但 C2 审核通过后仍可能被判定无资格。排查发现 `OrderService` 取车、`OrderChanges` 续租、`BookingPricing.applyDeposit` 模拟免押和 `PaymentService.freezeDeposit` 押金冻结全部把要求的准驾车型硬编码为 `"C1"`，与 `DriverLicenseService` 已支持 C2 的规则不一致。
- 修复：`DriverLicenseService.requiredClass(gearbox)` 统一映射——手动挡 `MANUAL` 要求 C1，自动挡 `AUTO`（及未知挡位默认值）要求 C2（C1/C2 均可）；上述资格检查读取车辆当前 `gearbox`，免押报价与押金冻结同样按挡位判断。保留原三参数 `applyDeposit` 的 C1 兼容语义，新增带 gearbox 的重载供实际报价路径使用。前端 `LICENSE_REQUIRED` / `RENEWAL_LICENSE_REQUIRED` / `LICENSE_CLASS_MISMATCH` 文案补充准驾车型说明，认证面板提示 C2 可租自动挡、手动挡需 C1。
- 验证：`DriverLicenseIntegrationTest` 补 C2 对自动挡合格/对手动挡不合格断言；`TimedSettlementIntegrationTest.licenseRequirementFollowsVehicleGearboxForQuotePaymentAndCheckout` 验证报价、首付押金冻结与交车按挡位传 C2/C1；`OrderChangeIntegrationTest` 续租桩改为按当前车辆挡位取所需车型。定向三类 **21 项通过**（12 + 7 + 2）；空 `driveflow_test` 库 Flyway 21 个迁移到 v29，全量 **161 项通过，0 失败 0 错误 0 跳过**；前端 `vue-tsc --noEmit`、`eslint src --max-warnings 0`、Vite production build 通过。未做浏览器人工验收。

## 新自然日订单统一执行驾驶资格校验（2026-12-30）

- 问题：`OrderService.fulfill` 原以 `startAt != null` 决定是否校验驾驶证；自然日新单仍由前端 `PortalHome`/`BookingView` 的「自然日租」支持，因此不能简单删除自然日下单。未认证用户可能新建自然日订单并在交车时绕过资格。
- 修复：V27 `V27__legacy_license_exemption.sql` 给 `rental_order` 增加 `license_check_exempt BOOLEAN NOT NULL DEFAULT FALSE`，只把迁移执行前已存在且 `start_at IS NULL` 的自然日订单回填 `TRUE`。`OrderService.fulfill` 现在只在 `startAt == null && license_check_exempt == true` 时豁免历史旧单；其他新单（包括新自然日单）一律按 `endAt` 的北京日期（无时刻则 `endDate`）与车辆挡位调用 `DriverLicenseService.eligibility`，不合格返回 `LICENSE_REQUIRED`。时分单原来的 `paidAndDeposited` 前置条件保持不变；自然日新单只新增资格校验。
- 测试：`TimedSettlementIntegrationTest` 新增 `newNaturalDayAndTimedOrdersBothEnforceLicenseAtCheckout`（同一未认证用户提交的自然日单和时分单都被 409 `LICENSE_REQUIRED` 拦下，自然日单新单标记为 FALSE，恢复资格后自然日单可交车）与 `migratedNaturalDayOrderRemainsQueryableAndCheckoutAllowedWithoutLicense`（模拟 V27 历史标记后可查询、列表可见、交车及还车继续可用）。两个测试先用 `doCallRealMethod` 走真实 `DriverLicenseService` 查询无证账号，而非只返回固定错误桩；受影响测试类补驾驶资格桩，未降低原有业务断言。
- 验证：空 `driveflow_test` 库 Flyway 22 个迁移到 v29，全量 **163 项通过，0 失败 0 错误 0 跳过**；定向 `TimedSettlementIntegrationTest`、`DModuleIntegrationTest`、`OrderIntegrationTest`、`MultistoreAccessIntegrationTest` 共 **73 项通过**。未做浏览器人工验收。
