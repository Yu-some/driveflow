# 预约审批

[M04 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M04-预约、审批与取消.md) · [后端规范](../../../../../../../README.md)

审批任务使用订单号关联。通过引擎 API 操作，与订单服务使用同一事务。

相关数据为 Flowable 引擎表。包名为 `com.driveflow.modules.workflow`，测试放在 `server/src/test/java/com/driveflow/modules/workflow/`。
