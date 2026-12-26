# 门店端 · 出车与还车

[M05 设计与验收](../../../../../docs/03-设计规格说明书/模块设计/M05-出车、还车与结算.md) · [对应后端](../../../../../server/src/main/java/com/driveflow/modules/handover) · [前端约定](../../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/handover.ts`，复用公共请求客户端。检查相邻里程、车况及照片归属，状态变更交给订单服务。
