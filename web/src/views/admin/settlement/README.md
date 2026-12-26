# 门店端 · 结算

[M05 设计与验收](../../../../../docs/03-设计规格说明书/模块设计/M05-出车、还车与结算.md) · [对应后端](../../../../../server/src/main/java/com/driveflow/modules/settlement) · [前端约定](../../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/settlement.ts`，复用公共请求客户端。按归还时冻结的金额登记实收，禁止重复入账。
