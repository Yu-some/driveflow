# 图件索引

[项目首页](../../README.md) · [文档总览](../README.md) · [开发清单](../../BACKLOG.md)

按图号查正文，点图源查看可编辑文件。SVG 直接保存对象和连线，Mermaid 使用 .mmd 文本，审批流程另附可编辑 BPMN 模型。SVG 和文内 Mermaid 按正文引用查看，已有位图在 out 子目录。样式依据见 [课件对照](../03-设计规格说明书/用例实现与课件对照.md)。

| 图号 | 图名 | 编辑源 | 插图 | 正文 |
| --- | --- | --- | --- | --- |
| 1-1 | 系统功能结构 | [MMD](planning/function-tree.mmd) | [PNG](planning/out/function-tree.png) | [项目开发计划书](../01-项目开发计划书/项目开发计划书.md) |
| 1-2 | 活动网络与关键路径 | [MMD](planning/critical-path.mmd) | [PNG](planning/out/critical-path.png) | [项目开发计划书](../01-项目开发计划书/项目开发计划书.md) |
| 2-1 | 系统用例图 | [SVG](usecase/overview.svg) | [PNG](usecase/out/overview.png) | [需求规格说明书](../02-需求规格说明书/需求规格说明书.md) |
| 2-2 | 提交预约后的对象快照 | [SVG](object/submitted-order.svg) | [PNG](object/out/submitted-order.png) | [用例规约与领域分析](../02-需求规格说明书/用例规约与领域分析.md) |
| 3-1 | 逻辑架构包图 | [SVG](package/logical-arch.svg) | [PNG](package/out/logical-arch.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-2 | 域模型类图 | [SVG](class/domain-model.svg) | [PNG](class/out/domain-model.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-3 | 设计类图 | [SVG](class/design-class.svg) | [PNG](class/out/design-class.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-3b | 审批与结算类协作 | [SVG](class/fulfillment-class.svg) | [PNG](class/out/fulfillment-class.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-3c | 门店与还车预约类图 | [SVG](class/store-returns.svg) | [PNG](class/out/store-returns.png) | [设计说明](../03-设计规格说明书/设计规格说明书.md) |
| 3-4 | 预约与审批活动图 | [SVG](activity/booking.svg) | [PNG](activity/out/booking.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-5 | 订单状态图 | [MMD](state/order.mmd) | [PNG](state/out/order.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-5b | 还车预约状态 | Mermaid | 正文内嵌 | [设计说明](../03-设计规格说明书/设计规格说明书.md) |
| 3-6 | 审批流程 BPMN | [SVG](workflow/approval.svg) · [BPMN](workflow/approval.bpmn) | [PNG](workflow/out/approval.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-7 | 物理部署图 | [SVG](deployment/physical-arch.svg) | [PNG](deployment/out/physical-arch.png) | [设计规格说明书](../03-设计规格说明书/设计规格说明书.md) |
| 3-8 | 提交预约鲁棒图 | [SVG](robustness/reserve.svg) | [PNG](robustness/out/reserve.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-9 | 提交预约序列图 | [SVG](sequence/reserve.svg) | [PNG](sequence/out/reserve.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-10 | 审批预约鲁棒图 | [SVG](robustness/approve.svg) | [PNG](robustness/out/approve.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-11 | 审批通过序列图 | [SVG](sequence/approve.svg) | [PNG](sequence/out/approve.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-12 | 确认收款鲁棒图 | [SVG](robustness/settle.svg) | [PNG](robustness/out/settle.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-13 | 确认收款序列图 | [SVG](sequence/settle.svg) | [PNG](sequence/out/settle.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-13b | 预约还车鲁棒图 | [SVG](robustness/return-appointment.svg) | [PNG](robustness/out/return-appointment.png) | [课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-13c | 预约还车序列图 | [SVG](sequence/return-appointment.svg) | [PNG](sequence/out/return-appointment.png) | [课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-14 | 构件依赖图 | [SVG](component/services.svg) | [PNG](component/out/services.png) | [用例实现与课件对照](../03-设计规格说明书/用例实现与课件对照.md) |
| 3-15 | 租赁与凭证 E-R 图 | [MMD](er/rental.mmd) | [PNG](er/out/rental.png) | [关系模型](../03-设计规格说明书/数据库/关系模型.md) |
| 3-16 | 车辆与运营 E-R 图 | [MMD](er/operations.mmd) | [PNG](er/out/operations.png) | [关系模型](../03-设计规格说明书/数据库/关系模型.md) |
| 3-17 | 履约操作人与消息收件人 E-R 图 | [SVG](er/actors.svg) | [PNG](er/out/actors.png) | [关系模型](../03-设计规格说明书/数据库/关系模型.md) |
| 3-18 | 门店与跨店流转 | Mermaid | 正文内嵌 | [关系模型](../03-设计规格说明书/数据库/关系模型.md) |

## 其他图表

- [用户故事地图](storymap/README.md) 按用户活动与优先级展开。
- [32 学时甘特图](../01-项目开发计划书/项目开发计划书.md) 以 Markdown 表格维护。
- [界面预览](../04-系统实现及部署报告/原型/README.md) 包含选车、订单、管理端及运营大屏。

更新时先修改源文件，再同步对应 PNG 和正文题注。切勿把审批、订单交接与实际结算混为同一业务状态。
