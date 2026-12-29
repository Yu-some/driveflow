-- D 模块：分店台账核对（与 ledger-seed.sql 配套）
-- 用法：mysql -h 127.0.0.1 -u <user> -p <db> < ledger-check.sql
-- 手算基准（十万单，每单 300.00 元）：
--   合计 100000 单 / 30000000.00 元 / 异地还车 10000 单
--   分店 1（天津中心店）33334 单、分店 2（天津南站测试店）33333 单、分店 4（北京南站测试店）33333 单

-- 一、按还车门店归集，WITH ROLLUP 末行为合计，可与上面手算逐格对照。
SELECT o.return_store_id AS 门店,
       COUNT(*) AS 结算单数,
       SUM(s.paid_amount) AS 已收款,
       SUM(o.pickup_store_id <> o.return_store_id) AS 异地还车,
       MIN(DATE(s.paid_at)) AS 最早入账,
       MAX(DATE(s.paid_at)) AS 最晚入账
  FROM settlement s JOIN rental_order o ON o.id = s.order_id
 WHERE o.order_no LIKE 'LDG%'
 GROUP BY o.return_store_id WITH ROLLUP;

-- 二、凭证唯一性与历史预约完整性：每单恰好一张凭证、一条已完成的还车预约。
SELECT (SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'LDG%') AS 订单数,
       (SELECT COUNT(DISTINCT receipt_no) FROM settlement s JOIN rental_order o ON o.id = s.order_id
         WHERE o.order_no LIKE 'LDG%') AS 不同凭证号,
       (SELECT COUNT(*) FROM settlement s JOIN rental_order o ON o.id = s.order_id
         WHERE o.order_no LIKE 'LDG%') AS 凭证数,
       (SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id = a.order_id
         WHERE o.order_no LIKE 'LDG%' AND a.status = 'COMPLETED') AS 已完成还车预约;

-- 三、与经营统计接口对账用的区间收入（接口 GET /api/v1/admin/statistics/stores 应返回同一合计）。
SELECT COALESCE(SUM(s.paid_amount),0) AS 区间已收款合计,
       COUNT(*) AS 区间结算单数
  FROM settlement s JOIN rental_order o ON o.id = s.order_id
 WHERE o.order_no LIKE 'LDG%'
   AND s.paid_at >= '2024-01-01 00:00:00' AND s.paid_at < '2024-06-30 00:00:00';