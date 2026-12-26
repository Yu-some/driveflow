# 出车与还车

[M05 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M05-出车、还车与结算.md) · [后端规范](../../../../../../../README.md)

检查相邻里程、车况及照片归属，状态变更交给订单服务。

相关数据为 handover、handover_photo。包名为 `com.driveflow.modules.handover`，测试放在 `server/src/test/java/com/driveflow/modules/handover/`。
