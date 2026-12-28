-- 由 acceptance.mjs 在本机专用库设置 @size、@monday。只追加确定性虚构历史。
SET time_zone='+00:00';
SET @admin=(SELECT id FROM user_account WHERE username='admin');
SET @version=(SELECT id FROM pricing_version WHERE version_no=1);
SET @have=(SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'HIST%');
SET @last_id=(SELECT COALESCE(MAX(id),1000000) FROM rental_order);
CREATE TEMPORARY TABLE digits (d INT PRIMARY KEY);
INSERT INTO digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
CREATE TEMPORARY TABLE numbers (n INT PRIMARY KEY);
INSERT INTO numbers WITH RECURSIVE ten(d) AS (SELECT 0 UNION ALL SELECT d+1 FROM ten WHERE d<9)
  SELECT a.d+10*b.d+100*c.d+1000*d.d+10000*e.d
  FROM ten a CROSS JOIN ten b CROSS JOIN ten c CROSS JOIN ten d CROSS JOIN ten e;
START TRANSACTION;
INSERT INTO user_account(id,username,password_hash,nickname,role,status)
  SELECT 10001+n,CONCAT('perfuser',n),password_hash,CONCAT('U',n),'USER','ACTIVE'
  FROM numbers JOIN user_account ON username='driver' WHERE n<9999 AND @have=0;
INSERT INTO user_account(id,username,password_hash,nickname,role,status)
  SELECT 20001+n,CONCAT('perfadmin',n),password_hash,CONCAT('A',n),'ADMIN','ACTIVE'
  FROM numbers JOIN user_account ON username='admin' WHERE n<50 AND @have=0;
INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status)
  SELECT 1001+n,CONCAT('PERF-',n),'Perf',CONCAT('Model',MOD(n,20)),IF(MOD(n,2)=0,'SUV','MPV'),5,300,'LISTED'
  FROM numbers WHERE n<993 AND @have=0;
INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
  SELECT id,status,DATE_SUB(@monday, INTERVAL 800 DAY) FROM vehicle WHERE id>=1001 AND @have=0;

-- 每辆车每周最多一单。首百位用户在各档均有结算单和不同状态的历史单。
INSERT INTO rental_order(id,created_at,order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                         vehicle_snapshot,quote_snapshot,rent_amount,overdue_amount)
  SELECT @last_id+1+n-@have,DATE_SUB(s,INTERVAL 1 DAY),CONCAT('HIST',LPAD(n,6,'0')),
    10001+IF(MOD(n,5)=0,MOD(n DIV 5,100),MOD(n,9999)),v.id,@version,s,DATE_ADD(s,INTERVAL 7 DAY),
    IF(MOD(n,7)=6 AND n>=500,'REJECTED','SETTLED'),
    JSON_OBJECT('id',v.id,'plateNo',v.plate_no,'brand',brand,'model',model,'dailyPrice',daily_price,'status',status),
    JSON_OBJECT('ruleVersion','1','quoteFingerprint',CONCAT('fixture-',n),'dailyPrice','300.00',
      'dailyAmounts',JSON_ARRAY('300.00','300.00','300.00','300.00','300.00','360.00','360.00'),
      'subtotal','2220.00','discount','222.00','total','1998.00','minDays',7,'rate','0.90'),
    1998,IF(MOD(n,7)=6 AND n>=500,NULL,0)
  FROM (SELECT n,DATE_SUB(@monday,INTERVAL (14+7*(n DIV 993)) DAY) s FROM numbers WHERE n>=@have AND n<@size) f
  JOIN vehicle v ON v.id=1001+MOD(n,993) ORDER BY n;
INSERT INTO handover(order_id,kind,operator_id,created_at,occurred_at,mileage_km,condition_note,model_snapshot)
  SELECT id,IF(d=0,'OUT','IN'),@admin,IF(d=0,start_date,end_date),IF(d=0,start_date,end_date),
         20000-100*(CAST(RIGHT(order_no,6) AS UNSIGNED) DIV 993)+d*80,'fixture',vehicle_snapshot->>'$.model'
  FROM rental_order CROSS JOIN digits WHERE d<2 AND id>@last_id AND status='SETTLED';
INSERT INTO settlement(order_id,receipt_no,paid_amount,paid_at,created_at,operator_id)
  SELECT id,CONCAT('R',order_no),rent_amount,end_date+INTERVAL 1 HOUR,end_date+INTERVAL 1 HOUR,@admin
  FROM rental_order WHERE id>@last_id AND status='SETTLED';
INSERT INTO order_event(order_id,seq,action,before_status,after_status,actor_id,actor_role,created_at,reason,payload,request_id)
  SELECT id,d+1,ELT(d+1,'SUBMIT',IF(status='REJECTED','REJECT','APPROVE'),'CHECKOUT','RETURN','SETTLE'),
    ELT(d,'PENDING','APPROVED','RENTING','RETURNED'),
    ELT(d+1,'PENDING',IF(status='REJECTED','REJECTED','APPROVED'),'RENTING','RETURNED','SETTLED'),
    IF(d=0,user_id,@admin),IF(d=0,'USER','ADMIN'),
    CASE d WHEN 0 THEN created_at WHEN 1 THEN created_at+INTERVAL 1 HOUR WHEN 2 THEN start_date
           WHEN 3 THEN end_date ELSE end_date+INTERVAL 1 HOUR END,
    IF(status='REJECTED' AND d=1,'fixture',NULL),JSON_OBJECT('orderNo',order_no),CONCAT(order_no,'-',d)
  FROM rental_order CROSS JOIN digits WHERE id>@last_id
    AND d<IF(status='SETTLED',5,2) ORDER BY id,d;
COMMIT;
