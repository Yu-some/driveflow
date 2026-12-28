# 组员代码放在哪里

四人共用一个仓库，按业务模块建分支。每人只需进入对应的后端包和页面目录，按需新建文件。公共启动入口和工程配置由全组共用。

[快速启动](README.md) · [任务依赖](BACKLOG.md) · [接口清单](docs/03-设计规格说明书/接口/接口清单.md) · [提交规范](CONTRIBUTING.md)

## 按模块查找

后端根目录为 [server/src/main/java/com/driveflow/modules](server/src/main/java/com/driveflow/modules)，页面根目录为 [web/src/views](web/src/views)。表中请求文件按需在 [web/src/api](web/src/api) 创建。现有登录相关请求在 [session.ts](web/src/api/session.ts)。

| 设计 | 后端包 | 页面目录 | 前端请求文件 |
| --- | --- | --- | --- |
| [M01 账号与资料](docs/03-设计规格说明书/模块设计/M01-账号、权限与文件.md) | [user](server/src/main/java/com/driveflow/modules/user) | [portal/user](web/src/views/portal/user)、[admin/user](web/src/views/admin/user) | `user.ts` |
| [M02 车辆与可用性](docs/03-设计规格说明书/模块设计/M02-车辆、检索与资讯.md) | [vehicle](server/src/main/java/com/driveflow/modules/vehicle) | [portal/vehicle](web/src/views/portal/vehicle)、[admin/vehicle](web/src/views/admin/vehicle) | `vehicle.ts` |
| [M02 资讯](docs/03-设计规格说明书/模块设计/M02-车辆、检索与资讯.md) | [news](server/src/main/java/com/driveflow/modules/news) | [portal/news](web/src/views/portal/news)、[admin/news](web/src/views/admin/news) | `news.ts` |
| [M03 计价与报价](docs/03-设计规格说明书/模块设计/M03-计价、优惠与报价.md) | [pricing](server/src/main/java/com/driveflow/modules/pricing) | [portal/pricing](web/src/views/portal/pricing)、[admin/pricing](web/src/views/admin/pricing) | `pricing.ts` |
| [M04 预约与订单](docs/03-设计规格说明书/模块设计/M04-预约、审批与取消.md) | [order](server/src/main/java/com/driveflow/modules/order) | [portal/order](web/src/views/portal/order)、[admin/order](web/src/views/admin/order) | `order.ts` |
| [M04 预约审批](docs/03-设计规格说明书/模块设计/M04-预约、审批与取消.md) | [workflow](server/src/main/java/com/driveflow/modules/workflow) | [admin/workflow](web/src/views/admin/workflow) | `workflow.ts` |
| [M05 出车与还车](docs/03-设计规格说明书/模块设计/M05-出车、还车与结算.md) | [handover](server/src/main/java/com/driveflow/modules/handover) | [admin/handover](web/src/views/admin/handover) | `handover.ts` |
| [M05 结算](docs/03-设计规格说明书/模块设计/M05-出车、还车与结算.md) | [settlement](server/src/main/java/com/driveflow/modules/settlement) | [admin/settlement](web/src/views/admin/settlement) | `settlement.ts` |
| [多门店、调度与接待](docs/03-设计规格说明书/设计规格说明书.md#多门店构件与调用边界) | [store](server/src/main/java/com/driveflow/modules/store)、[还车预约](server/src/main/java/com/driveflow/modules/order/ReturnAppointments.java) | [门店工作台](web/src/views/admin/StoreDesk.vue)、[用户还车预约](web/src/components/ReturnBooking.vue) | `stores.ts`、`order.ts` |
| [M06 事件与时间轴](docs/03-设计规格说明书/模块设计/M06-事件追溯与站内消息.md) | [trace](server/src/main/java/com/driveflow/modules/trace) | [portal/trace](web/src/views/portal/trace)、[admin/trace](web/src/views/admin/trace) | `trace.ts` |
| [M06 站内信](docs/03-设计规格说明书/模块设计/M06-事件追溯与站内消息.md) | [message](server/src/main/java/com/driveflow/modules/message) | [portal/message](web/src/views/portal/message) | `message.ts` |
| [M07 经营统计](docs/03-设计规格说明书/模块设计/M07-经营统计与数据大屏.md) | [statistics](server/src/main/java/com/driveflow/modules/statistics) | [dashboard](web/src/views/dashboard) | `statistics.ts` |

## 以新增车辆检索为例

1. 从最新 main 开一个任务分支。打开 M02，核对查询参数、返回字段和 T02、T03、T10 的相关用例。
2. 在 `modules/vehicle` 写 controller、service、mapper 和 DTO。涉及字段修改时向 [迁移目录](server/src/main/resources/db/migration) 追加脚本。
3. 在 `web/src/api/vehicle.ts` 封装请求，用户查询页写在 `portal/vehicle`，管理员维护页写在 `admin/vehicle`。在路由表注册页面。
4. 在 [后端测试目录](server/src/test/java/com/driveflow) 下按相同包名补测试。按 [联调说明](deploy/README.md) 跑检查，附测试结果和脱敏截图后提 PR。

## 公共区域

- [server](server/README.md) 的 common、security、config 管理响应、幂等、认证和开发数据。[流程文件](server/src/main/resources/processes) 由审批模块维护。
- [web](web/README.md) 的 router、layouts、stores、components 和 api/client.ts 由各页面共享。两人同时改路由时先同步各自的路径和权限。
- [deploy](deploy/README.md) 管理本地配置与启动。[tests/perf](tests/perf/README.md) 放性能脚本。设计与离线原型留在 [docs](docs/README.md)。
