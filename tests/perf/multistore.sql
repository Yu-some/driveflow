-- 仅在由 lab.mjs 初始化的隔离库执行。已有历史租赁数据供多个专项实验共用。
START TRANSACTION;

INSERT INTO store(id,city,name,address,phone)
WITH RECURSIVE ids(n) AS (SELECT 7 UNION ALL SELECT n+1 FROM ids WHERE n<100)
SELECT n,IF(MOD(n,2)=0,'天津','北京'),CONCAT('Perf Store ',n),'Fixture address','000-00000000' FROM ids;

INSERT INTO store_time_slot(store_id,start_hour)
SELECT s.id,t.start_hour FROM store s CROSS JOIN store_time_slot t WHERE s.id>6 AND t.store_id=1;

UPDATE vehicle SET home_store_id=1+MOD(id-1001,100),current_store_id=1+MOD(id-1001,100) WHERE id>=1001;
UPDATE user_account SET store_id=1+(id-20001) WHERE id BETWEEN 20001 AND 20010;

INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status)
SELECT id,1+MOD(CAST(RIGHT(order_no,6) AS UNSIGNED),100),end_date,10,0,'history fixture',0,
       IF(status='SETTLED','COMPLETED','REJECTED')
FROM rental_order WHERE order_no LIKE 'HIST%';

INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                         vehicle_snapshot,quote_snapshot,rent_amount,pickup_store_id,return_store_id)
SELECT CONCAT('MSA',LPAD(v.id-1601,3,'0')),10001+v.id-1601,v.id,p.id,@today,@today + INTERVAL 7 DAY,'RENTING',
       JSON_OBJECT('model',v.model),
       JSON_OBJECT('ruleVersion','1','quoteFingerprint','fixture','dailyPrice','300.00',
         'dailyAmounts',JSON_ARRAY('300.00','300.00','300.00','300.00','300.00','360.00','360.00'),
         'subtotal','2220.00','discount','222.00','total','1998.00','minDays',7,'rate','0.90',
         'pickupStoreId',v.current_store_id,'returnStoreId',v.current_store_id,'relocationFee','0.00'),
       1998,v.current_store_id,v.current_store_id
FROM vehicle v JOIN pricing_version p ON p.version_no=1 WHERE v.id BETWEEN 1601 AND 1802;

INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot,store_id)
SELECT o.id,'OUT',u.id,CURRENT_TIMESTAMP(3),100,'fixture',o.vehicle_snapshot->>'$.model',o.pickup_store_id
FROM rental_order o JOIN user_account u ON u.username='admin' WHERE o.order_no LIKE 'MSA%';

COMMIT;
