# 车辆与可用性

[M02 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M02-车辆、检索与资讯.md) · [后端规范](../../../../../../../README.md)

维护车辆和状态历史。查询空闲日期时调用订单服务，用户响应不含车牌。

相关数据为 vehicle、vehicle_image、vehicle_status_history。包名为 `com.driveflow.modules.vehicle`，测试放在 `server/src/test/java/com/driveflow/modules/vehicle/`。
