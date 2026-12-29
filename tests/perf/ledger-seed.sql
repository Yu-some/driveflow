-- D 模块：历史还车预约与分店台账造数（十万单，可手算复核）
-- 用法：mysql -h 127.0.0.1 -u <user> -p <db> < ledger-seed.sql
-- 目标库：driveflow（开发库；测试库 driveflow_test 不放造数，避免影响自动化用例）
-- 口径：每单成交租金与已收款均为 300.00 元；订单按 n 轮流归属门店 1 / 2 / 4；
--       每 10 单有 1 单异地还车（还车门店按下一家门店取值）；历史落库区间 2024-01-01 ~ 2024-06-30。
-- 手算预期：结算单 100000 张，已收款合计 30000000.00 元；
--           分店 1 收 33334 单、分店 2 与分店 4 各 33333 单；
--           异地还车共 10000 单（三店分别为 3334 / 3333 / 3333）。
-- 清理：见文件末尾注释。
SET SESSION cte_max_recursion_depth = 200000;

INSERT INTO user_account(username,password_hash,nickname,role,status)
SELECT 'ledger_demo','!','历史台账承租人','USER','ACTIVE'
WHERE NOT EXISTS (SELECT 1 FROM user_account WHERE username='ledger_demo');
INSERT INTO user_account(username,password_hash,nickname,role,status)
SELECT 'ledger_admin','!','历史台账经办人','ADMIN','ACTIVE'
WHERE NOT EXISTS (SELECT 1 FROM user_account WHERE username='ledger_admin');

INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
SELECT 'LDG-0001','demo','LDG','SUV',5,300.00,'LISTED',1,1
WHERE NOT EXISTS (SELECT 1 FROM vehicle WHERE plate_no='LDG-0001');

SET @ledger_user = (SELECT id FROM user_account WHERE username='ledger_demo');
SET @ledger_admin = (SELECT id FROM user_account WHERE username='ledger_admin');
SET @ledger_car = (SELECT id FROM vehicle WHERE plate_no='LDG-0001');
SET @ledger_pricing = (SELECT id FROM pricing_version ORDER BY version_no DESC, id DESC LIMIT 1);
SET @ledger_rule = (SELECT version_no FROM pricing_version WHERE id = @ledger_pricing);

-- 1) 十万单历史订单，全部为已结算终态；门店轮转与异地还车按 n 取模固定，快照字段与订单详情口径一致。
--    下单时间回填到取车日，避免历史单挤占后台订单列表首屏。
INSERT INTO rental_order(created_at,order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                         vehicle_snapshot,quote_snapshot,rent_amount,overdue_amount,
                         pickup_store_id,return_store_id,relocation_fee)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < 100000),
route AS (
    SELECT n,
           ELT(MOD(n-1,3)+1,1,2,4) AS ret_store,
           IF(MOD(n,10)=0, ELT(MOD(MOD(n-1,3)+1,3)+1,1,2,4), ELT(MOD(n-1,3)+1,1,2,4)) AS pickup_store,
           DATE_ADD('2024-01-01', INTERVAL MOD(n-1,180) DAY) AS pickup_day
      FROM seq
)
SELECT TIMESTAMP(pickup_day, '09:00:00'),
       CONCAT('LDG',LPAD(n,6,'0')), @ledger_user, @ledger_car, @ledger_pricing,
       pickup_day, DATE_ADD(pickup_day, INTERVAL 2 DAY), 'SETTLED',
       JSON_OBJECT('id',@ledger_car,'plateNo','LDG-0001','brand','demo','model','LDG',
                   'dailyPrice','300.00','status','LISTED'),
       JSON_OBJECT('ruleVersion',CAST(@ledger_rule AS CHAR),'quoteFingerprint',CONCAT('LDG-',LPAD(n,6,'0')),
                   'dailyAmounts',JSON_ARRAY('300.00','300.00'),'subtotal','600.00','discount','0.00',
                   'total','300.00','dailyPrice','300.00','minDays',1,'rate','1.00',
                   'pickupStoreId',pickup_store,'returnStoreId',ret_store,'relocationFee','0.00'),
       300.00, 0.00, pickup_store, ret_store, 0.00
  FROM route
 ORDER BY n;

-- 2) 每单一条历史还车预约，已完成为终态，时段取 9 ~ 17 点营业时段整数小时。
INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status)
SELECT o.id, o.return_store_id, o.end_date, 9+MOD(o.id,9), MOD(o.id,10)=0,
       '历史还车预约（台账造数）', 0.00, 'COMPLETED'
  FROM rental_order o
 WHERE o.order_no LIKE 'LDG%'
 ORDER BY o.id;

-- 3) 每单一张收款凭证，北京营业时间 9~17 点折成 UTC 1~9 点存入 DATETIME，
--    与应用的 Clock.systemUTC()/connectionTimeZone=UTC 实际写入语义一致；凭证号由订单号派生保证唯一。
INSERT INTO settlement(order_id,receipt_no,paid_amount,paid_at,operator_id,relocation_fee,fee_adjustment)
SELECT o.id, CONCAT('LDG-RCPT-',o.order_no), 300.00,
       TIMESTAMP(o.end_date, SEC_TO_TIME((1+MOD(o.id,9))*3600)), @ledger_admin, 0.00, 0.00
  FROM rental_order o
 WHERE o.order_no LIKE 'LDG%'
 ORDER BY o.id;

SELECT (SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'LDG%') AS 历史订单,
       (SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id
         WHERE o.order_no LIKE 'LDG%') AS 历史还车预约,
       (SELECT COUNT(*) FROM settlement s JOIN rental_order o ON o.id=s.order_id
         WHERE o.order_no LIKE 'LDG%') AS 收款凭证,
       (SELECT SUM(s.paid_amount) FROM settlement s JOIN rental_order o ON o.id=s.order_id
         WHERE o.order_no LIKE 'LDG%') AS 已收款合计;

-- 清理（需要时逐条执行）：
-- DELETE a FROM return_appointment a JOIN rental_order o ON o.id=a.order_id WHERE o.order_no LIKE 'LDG%';
-- DELETE s FROM settlement s JOIN rental_order o ON o.id=s.order_id WHERE o.order_no LIKE 'LDG%';
-- DELETE FROM rental_order WHERE order_no LIKE 'LDG%';
-- DELETE FROM vehicle WHERE plate_no='LDG-0001';
-- DELETE FROM user_account WHERE username IN ('ledger_demo','ledger_admin');
