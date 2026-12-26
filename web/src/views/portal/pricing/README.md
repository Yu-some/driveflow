# 用户端 · 计价与报价

[M03 设计与验收](../../../../../docs/03-设计规格说明书/模块设计/M03-计价、优惠与报价.md) · [对应后端](../../../../../server/src/main/java/com/driveflow/modules/pricing) · [前端约定](../../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/pricing.ts`，复用公共请求客户端。管理价格版本和阶梯折扣。服务端逐日计价，核对七天 1998 元算例。
