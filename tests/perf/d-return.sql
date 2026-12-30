-- D 模块 P07/P09 压测夹具：200 笔跨店在租订单 + 4 笔余位样例订单。
-- 取车店 11-20、归还店 1-10（归还店账号沿用 multistore.sql 绑定的 perfadmin0-9），
-- 每单独立车辆、独立 OUT 凭证与一条 APPROVED 还车预约，归还店每时段不超容量 3。
-- DMSQ0001-0004 用于 NFR29 的余位/改约/满额样例（取还店同为 71，不参与跨店入库）。
-- 由 tests/perf/d-multistore.mjs seed 调用；重复执行先清理再重建，不改表结构。
SET @today = CURDATE();
SET @admin = (SELECT id FROM user_account WHERE username='admin');
SET @version = (SELECT id FROM pricing_version WHERE version_no=1);

START TRANSACTION;

DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
  JOIN rental_order o ON o.id=h.order_id WHERE o.order_no LIKE 'DMS%';
DELETE h FROM handover h JOIN rental_order o ON o.id=h.order_id WHERE o.order_no LIKE 'DMS%';
DELETE FROM return_appointment WHERE order_id IN (SELECT id FROM rental_order WHERE order_no LIKE 'DMS%');
DELETE FROM vehicle_transfer WHERE order_id IN (SELECT id FROM rental_order WHERE order_no LIKE 'DMS%');
DELETE FROM notification WHERE event_id IN (SELECT id FROM order_event
  WHERE order_id IN (SELECT id FROM rental_order WHERE order_no LIKE 'DMS%'));
DELETE FROM order_event WHERE order_id IN (SELECT id FROM rental_order WHERE order_no LIKE 'DMS%');
DELETE FROM rental_order WHERE order_no LIKE 'DMS%';
DELETE FROM vehicle_status_history WHERE vehicle_id BETWEEN 3001 AND 3204;
DELETE FROM vehicle WHERE id BETWEEN 3001 AND 3204;

INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<200)
SELECT 3000+n,CONCAT('DMSA-',LPAD(n,3,'0')),'Perf',CONCAT('Model',MOD(n,20)),
       IF(MOD(n,2)=0,'SUV','MPV'),5,300,'LISTED',1+((n-1)%10),1+((n-1)%10)
FROM seq;

INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
VALUES (3201,'DMSQ-001','Perf','ModelQ1','SUV',5,300,'LISTED',71,71),
       (3202,'DMSQ-002','Perf','ModelQ2','SUV',5,300,'LISTED',71,71),
       (3203,'DMSQ-003','Perf','ModelQ3','SUV',5,300,'LISTED',71,71),
       (3204,'DMSQ-004','Perf','ModelQ4','SUV',5,300,'LISTED',71,71);

INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
SELECT id,'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY) FROM vehicle WHERE id BETWEEN 3001 AND 3204;

-- 每单一个用户（perfuser0-49）与一辆独立车；取车店 11-20 与归还店 1-10 成对跨店。
INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                         vehicle_snapshot,quote_snapshot,rent_amount,pickup_store_id,return_store_id,relocation_fee)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<200)
SELECT CONCAT('DMSA',LPAD(n,4,'0')),10001+((n-1)%50),3000+n,@version,@today,@today + INTERVAL 7 DAY,'RENTING',
       JSON_OBJECT('model',v.model),
       JSON_OBJECT('ruleVersion','1','quoteFingerprint',CONCAT('d-fixture-',n),'dailyPrice','300.00',
         'dailyAmounts',JSON_ARRAY('300.00','300.00','300.00','300.00','300.00','360.00','360.00'),
         'subtotal','2220.00','discount','222.00','total','1998.00','minDays',7,'rate','0.90',
         'pickupStoreId',10+1+((n-1)%10),'returnStoreId',1+((n-1)%10),'relocationFee','200.00'),
       1998,10+1+((n-1)%10),1+((n-1)%10),200
FROM seq JOIN vehicle v ON v.id=3000+n;

INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                         vehicle_snapshot,quote_snapshot,rent_amount,pickup_store_id,return_store_id,relocation_fee)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<4)
SELECT CONCAT('DMSQ',LPAD(n,4,'0')),10000+n,3200+n,@version,@today,@today + INTERVAL 7 DAY,'RENTING',
       JSON_OBJECT('model',v.model),
       JSON_OBJECT('ruleVersion','1','quoteFingerprint',CONCAT('d-sample-',n),'dailyPrice','300.00',
         'dailyAmounts',JSON_ARRAY('300.00','300.00','300.00','300.00','300.00','360.00','360.00'),
         'subtotal','2220.00','discount','222.00','total','1998.00','minDays',7,'rate','0.90',
         'pickupStoreId',71,'returnStoreId',71,'relocationFee','0.00'),
       1998,71,71,0
FROM seq JOIN vehicle v ON v.id=3200+n;

INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot,store_id,accepted_at)
SELECT o.id,'OUT',@admin,NOW(3),100,'d fixture',o.vehicle_snapshot->>'$.model',o.pickup_store_id,NOW(3)
FROM rental_order o WHERE o.order_no LIKE 'DMSA%';

-- 归还店 1-10 明日 9-15 点，每店每小时 3 笔，正好等于默认容量 3，不制造超订。
INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status,reviewer_id)
SELECT o.id,o.return_store_id,@today + INTERVAL 1 DAY,
       9+(((CAST(RIGHT(o.order_no,4) AS UNSIGNED)-1) DIV 10) DIV 3),0,'d fixture',200,'APPROVED',@admin
FROM rental_order o WHERE o.order_no LIKE 'DMSA%';

COMMIT;
