# 事件与时间轴

[M06 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M06-事件追溯与站内消息.md) · [后端规范](../../../../../../../README.md)

同一订单的事件有序追加，按查看权限脱敏。

相关数据为 order_event。包名为 `com.driveflow.modules.trace`，测试放在 `server/src/test/java/com/driveflow/modules/trace/`。
