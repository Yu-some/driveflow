# 预约与订单

[M04 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M04-预约、审批与取消.md) · [后端规范](../../../../../../../README.md)

统一迁移订单状态。锁车后重查占用，复算报价并保存快照。

相关数据为 rental_order。包名为 `com.driveflow.modules.order`，测试放在 `server/src/test/java/com/driveflow/modules/order/`。
