# 03　设计规格说明书

[项目首页](../../README.md) · [文档总览](../README.md) · [开发清单](../../BACKLOG.md) · [图件索引](../uml/README.md)

涉及共同写入的改动先对照订单状态和事务范围，再修改模块、表结构与接口。设计文档沿用同一组编号，示例金额和日期与需求章节保持一致。

| 阅读顺序 | 内容 |
| --- | --- |
| [设计规格说明书](设计规格说明书.md) | 分层、核心类说明、活动、状态、事务、部署与设计阶段 AI 使用说明 |
| [架构决策记录](架构决策记录.md) | 五项方案比较、理由、代价和验证 |
| [用例实现与课件对照](用例实现与课件对照.md) | 预约、审批、收款的鲁棒图与序列图，构件和架构视图 |
| [模块设计](模块设计/README.md) | 各项工作的页面、服务、数据、接口、依赖和验收 |
| [数据库关系模型](数据库/关系模型.md) | 租赁、交接、运营和凭证的 E-R 模型 |
| [数据库字典](数据库/数据字典.md) | 20 张表的字段、精度、约束、外键与索引 |
| [接口规范](接口/接口规范.md) | 授权、幂等、事务及请求和错误示例 |
| [接口清单](接口/接口清单.md) | 按方法和路径查看 57 项操作 |
| [OpenAPI 3.0.3](接口/openapi.json) | 可导入接口工具的设计文件 |
| [预约审批流程](../uml/workflow/approval.bpmn) | 可编辑的非执行 BPMN 模型 |

## 章节插图

- [图 3-1　逻辑架构包图](../uml/package/out/logical-arch.png)
- [图 3-2　域模型类图](../uml/class/out/domain-model.png)
- [图 3-3　设计类图](../uml/class/out/design-class.png)
- [图 3-3b　审批与结算类协作](../uml/class/out/fulfillment-class.png)
- [图 3-4　预约与审批活动图](../uml/activity/out/booking.png)
- [图 3-5　订单状态图](../uml/state/out/order.png)
- [图 3-6　审批流程 BPMN](../uml/workflow/out/approval.png)
- [图 3-7　物理部署图](../uml/deployment/out/physical-arch.png)
- [图 3-8　提交预约鲁棒图](../uml/robustness/out/reserve.png)
- [图 3-9　提交预约序列图](../uml/sequence/out/reserve.png)
- [图 3-10　审批预约鲁棒图](../uml/robustness/out/approve.png)
- [图 3-11　审批通过序列图](../uml/sequence/out/approve.png)
- [图 3-12　确认收款鲁棒图](../uml/robustness/out/settle.png)
- [图 3-13　确认收款序列图](../uml/sequence/out/settle.png)
- [图 3-14　构件依赖图](../uml/component/out/services.png)
- [图 3-3c　门店、车辆与还车预约类图](../uml/class/store-returns.svg)
- [图 3-5b　还车预约状态](设计规格说明书.md#图-3-5b还车预约状态)
- [图 3-13b　还车预约鲁棒图](../uml/robustness/return-appointment.svg)
- [图 3-13c　还车预约序列图](../uml/sequence/return-appointment.svg)
- [图 3-18　门店与流转 E-R 图](数据库/关系模型.md#图-3-18门店与跨店流转)
- [图 3-15　租赁与凭证 E-R 图](../uml/er/out/rental.png)
- [图 3-16　车辆与运营 E-R 图](../uml/er/out/operations.png)
- [图 3-17　履约操作人与消息收件人 E-R 图](../uml/er/out/actors.png)

## 联调入口

按 [数据库约束](数据库/README.md) 准备虚构数据，按 [接口约定](接口/README.md) 调用。若提交预约后报价、占用或事件不一致，先对照 [业务规则](../02-需求规格说明书/业务规则.md)，再检查模块间的调用顺序。
