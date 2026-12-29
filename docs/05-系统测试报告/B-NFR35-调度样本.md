# NFR35 人工调度样本（给 P09）

P09 由 A 牵头，B 提供可复用的样本查询与预期结果，避免压测时临时找车。

## 1. 样本

脚本：`tests/perf/b-dispatch-samples.sql`，共三段只读查询，在压测库执行。

```bash
mysql -h127.0.0.1 -P3307 -uroot -p driveflow_perf_b < tests/perf/b-dispatch-samples.sql
```

| 段 | 用途 | 期望结果 |
| --- | --- | --- |
| 一 | 找有在途订单（`PENDING` / `APPROVED` / `RENTING`）的车 | 对该车调 `POST /api/v1/admin/transfers` 返回 409 `TRANSFER_CONFLICT` |
| 二 | 找已有待审调拨的车 | 再次申请返回 409 `TRANSFER_CONFLICT` |
| 三 | 找干净车及同城另一家门店 | 申请返回 `PENDING`；总部 `POST /admin/transfers/{id}/decision` 批准后 `current_store_id` 变为 `to_store_id` |

## 2. 与调度的约定

- 申请：`POST /api/v1/admin/transfers`，入参 `{vehicleId, toStoreId}`；调用方必须是车辆当前门店的门店管理员或总部
- 批准：`POST /api/v1/admin/transfers/{id}/decision`，入参 `{approve: true|false}`；仅总部可调用
- 批准时复核：车辆仍在 `from_store_id`、无在途订单、目标门店存在，任一不满足即 409 `TRANSFER_CONFLICT` 或 400 `INVALID_STORE`
- 写入实现：`VehicleLifecycle.relocate`，与还车入库共用同一入口

## 3. 造样本的方式

订单与调拨不直接写库，建议用接口生成：

1. 用演示用户登录，对目标车下一单，得到场景一
2. 用门店管理员对另一辆车申请调度但不批准，得到场景二
3. 剩余列车中取一辆，即为场景三

## 4. 注意

- 本脚本不写数据，重复执行安全
- 场景一、二的车不要用于并发抢单实验，避免相互干扰
- 若目标库没有在途订单，先跑 D 的历史账单造数或前端下一单
