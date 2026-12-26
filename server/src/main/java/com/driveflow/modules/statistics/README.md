# 经营统计

[M07 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M07-经营统计与数据大屏.md) · [后端规范](../../../../../../../README.md)

实收按入账日统计，利用率没有分母时返回 null。大屏仅限管理员。

相关数据为 只读订单、车辆状态历史及结算记录。包名为 `com.driveflow.modules.statistics`，测试放在 `server/src/test/java/com/driveflow/modules/statistics/`。
