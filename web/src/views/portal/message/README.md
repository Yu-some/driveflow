# 用户端 · 站内信

[M06 设计与验收](../../../../../docs/03-设计规格说明书/模块设计/M06-事件追溯与站内消息.md) · [对应后端](../../../../../server/src/main/java/com/driveflow/modules/message) · [前端约定](../../../../README.md)

在此添加 Vue 页面和局部组件。接口调用放在 `web/src/api/message.ts`，复用公共请求客户端。按收件人过滤消息，按事件去重，事务提交后再推送。
