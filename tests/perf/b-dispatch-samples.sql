-- NFR35 人工调度样本（P09 用），只读查询，不修改任何数据。
-- 在压测或演示库执行，例如 driveflow_perf_b。

-- 一、有在途订单的车：申请调度应返回 409 TRANSFER_CONFLICT
SELECT v.id AS vehicle_id, v.plate_no, v.current_store_id, o.id AS order_id, o.status
FROM vehicle v
JOIN rental_order o ON o.vehicle_id = v.id
WHERE v.status = 'LISTED'
  AND o.status IN ('PENDING', 'APPROVED', 'RENTING')
ORDER BY v.id
LIMIT 5;

-- 二、已有待审调拨的车：再次申请应返回 409 TRANSFER_CONFLICT
SELECT t.id AS transfer_id, t.vehicle_id, v.plate_no,
       t.from_store_id, t.to_store_id, t.status
FROM vehicle_transfer t
JOIN vehicle v ON v.id = t.vehicle_id
WHERE t.status = 'PENDING'
ORDER BY t.id
LIMIT 5;

-- 三、干净车与可调目标店：申请应成功并进入 PENDING，总部批准后 current_store_id 变更
SELECT v.id AS vehicle_id, v.plate_no, v.current_store_id,
       (SELECT s2.id
        FROM store s2
        JOIN store s1 ON s1.id = v.current_store_id
        WHERE s2.city = s1.city AND s2.id <> s1.id
        ORDER BY s2.id
        LIMIT 1) AS to_store_id
FROM vehicle v
WHERE v.status = 'LISTED'
  AND NOT EXISTS (SELECT 1 FROM rental_order o
                  WHERE o.vehicle_id = v.id AND o.status IN ('PENDING', 'APPROVED', 'RENTING'))
  AND NOT EXISTS (SELECT 1 FROM vehicle_transfer t
                  WHERE t.vehicle_id = v.id AND t.status = 'PENDING')
ORDER BY v.id
LIMIT 5;
