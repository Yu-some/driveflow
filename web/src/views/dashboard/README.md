# 运营大屏 · 经营统计

[M07 设计与验收](../../../../docs/03-设计规格说明书/模块设计/M07-经营统计与数据大屏.md) · [对应后端](../../../../server/src/main/java/com/driveflow/modules/statistics) · [前端约定](../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/statistics.ts`，复用公共请求客户端。实收按入账日统计，利用率没有分母时返回 null。大屏仅限管理员。
