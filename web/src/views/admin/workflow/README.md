# 门店端 · 预约审批

[M04 设计与验收](../../../../../docs/03-设计规格说明书/模块设计/M04-预约、审批与取消.md) · [对应后端](../../../../../server/src/main/java/com/driveflow/modules/workflow) · [前端约定](../../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/workflow.ts`，复用公共请求客户端。审批任务使用订单号关联。通过引擎 API 操作，与订单服务使用同一事务。
