# 结算

[M05 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M05-出车、还车与结算.md) · [后端规范](../../../../../../../README.md)

按归还时冻结的金额登记实收，禁止重复入账。

相关数据为 settlement。包名为 `com.driveflow.modules.settlement`，测试放在 `server/src/test/java/com/driveflow/modules/settlement/`。
