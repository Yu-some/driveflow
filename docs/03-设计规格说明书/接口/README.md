# 接口设计

[接口规范与 JSON 示例](接口规范.md) · [57 项操作清单](接口清单.md) · [OpenAPI 3.0.3](openapi.json) · [模块设计](../模块设计/README.md)

把同目录的 openapi.json 导入接口管理工具查看参数、返回类型和对象结构。公共路径前缀为 /api/v1，已实现的服务见接口规范。日期使用北京时间自然日，订单金额用以元计的两位小数字符串表示。提交预约只传确认指纹，不接受客户端指定的成交金额。

对照示例时用车辆 101 和 2027-01-04 至 2027-01-11。依次阅读 POST /quotes、POST /orders、POST /admin/orders/{id}/decision、checkout、return-slots、return-appointments、还车审批、return、settle 与订单事件查询。写操作的重试条件详见接口规范。
