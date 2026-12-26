# 站内信

[M06 设计、接口和验收用例](../../../../../../../../docs/03-设计规格说明书/模块设计/M06-事件追溯与站内消息.md) · [后端规范](../../../../../../../README.md)

按收件人过滤消息，按事件去重，事务提交后再推送。

相关数据为 notification。包名为 `com.driveflow.modules.message`，测试放在 `server/src/test/java/com/driveflow/modules/message/`。
