# 门店端 · 事件与时间轴

[M06 设计与验收](../../../../../docs/03-设计规格说明书/模块设计/M06-事件追溯与站内消息.md) · [对应后端](../../../../../server/src/main/java/com/driveflow/modules/trace) · [前端约定](../../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/trace.ts`，复用公共请求客户端。同一订单的事件有序追加，按查看权限脱敏。
