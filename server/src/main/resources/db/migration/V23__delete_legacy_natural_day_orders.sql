-- 删除所有历史自然日旧单（rental_order.start_at IS NULL）及其关联业务数据。
-- 新预约只支持分时；执行后不再保留自然日旧单。该迁移不可逆，执行前请确认备份策略。
-- 按外键依赖顺序清理子表，避免遗留孤立记录。

-- 订单事件通知（order_event 的子表）
DELETE n FROM notification n
  JOIN order_event e ON n.event_id = e.id
  JOIN rental_order o ON e.order_id = o.id
 WHERE o.start_at IS NULL;

-- 服务工单事件/照片与售后案件（售后案件同时引用订单、交接单和工单）
DELETE se FROM service_request_event se
  JOIN service_request sr ON se.request_id = sr.id
  JOIN rental_order o ON sr.order_id = o.id
 WHERE o.start_at IS NULL;
-- service_request_photo 在 V26 才创建：空库执行到 V23 时尚不存在，按表是否存在条件执行。
SET @v23_has_service_request_photo = (
  SELECT COUNT(*) FROM information_schema.tables
   WHERE table_schema = DATABASE() AND table_name = 'service_request_photo');
SET @v23_sql = IF(@v23_has_service_request_photo > 0,
  'DELETE sp FROM service_request_photo sp JOIN service_request sr ON sp.request_id = sr.id JOIN rental_order o ON sr.order_id = o.id WHERE o.start_at IS NULL',
  'SELECT 1');
PREPARE v23_stmt FROM @v23_sql;
EXECUTE v23_stmt;
DEALLOCATE PREPARE v23_stmt;
DELETE a FROM after_rental_case a
  JOIN rental_order o ON a.order_id = o.id
 WHERE o.start_at IS NULL;

-- 交接与自助交接
DELETE hp FROM handover_photo hp
  JOIN handover h ON hp.handover_id = h.id
  JOIN rental_order o ON h.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE sh FROM self_handover sh
  JOIN rental_order o ON sh.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE h FROM handover h
  JOIN rental_order o ON h.order_id = o.id
 WHERE o.start_at IS NULL;

-- 服务工单
DELETE sr FROM service_request sr
  JOIN rental_order o ON sr.order_id = o.id
 WHERE o.start_at IS NULL;

-- 支付：先解绑支付流水自引用并删除支付会话，再删除流水
-- payment_session 在 V24 才创建：仅升级已有旧单的库时存在。
SET @v23_has_payment_session = (
  SELECT COUNT(*) FROM information_schema.tables
   WHERE table_schema = DATABASE() AND table_name = 'payment_session');
SET @v23_sql = IF(@v23_has_payment_session > 0,
  'DELETE ps FROM payment_session ps JOIN rental_order o ON ps.order_id = o.id WHERE o.start_at IS NULL',
  'SELECT 1');
PREPARE v23_stmt FROM @v23_sql;
EXECUTE v23_stmt;
DEALLOCATE PREPARE v23_stmt;
UPDATE payment_entry p
  JOIN rental_order o ON p.order_id = o.id
   SET p.source_entry_id = NULL
 WHERE o.start_at IS NULL;
DELETE p FROM payment_entry p
  JOIN rental_order o ON p.order_id = o.id
 WHERE o.start_at IS NULL;

-- 其余直接引用订单的业务数据
DELETE i FROM invoice_request i
  JOIN rental_order o ON i.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE l FROM loyalty_point_entry l
  JOIN rental_order o ON l.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE qc FROM order_change_quote qc
  JOIN rental_order o ON qc.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE ch FROM order_change ch
  JOIN rental_order o ON ch.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE e FROM order_event e
  JOIN rental_order o ON e.order_id = o.id
 WHERE o.start_at IS NULL;
-- order_pickup_guide（V26）和 order_reminder（V25）在空库执行到 V23 时尚未创建。
SET @v23_has_order_pickup_guide = (
  SELECT COUNT(*) FROM information_schema.tables
   WHERE table_schema = DATABASE() AND table_name = 'order_pickup_guide');
SET @v23_sql = IF(@v23_has_order_pickup_guide > 0,
  'DELETE g FROM order_pickup_guide g JOIN rental_order o ON g.order_id = o.id WHERE o.start_at IS NULL',
  'SELECT 1');
PREPARE v23_stmt FROM @v23_sql;
EXECUTE v23_stmt;
DEALLOCATE PREPARE v23_stmt;
SET @v23_has_order_reminder = (
  SELECT COUNT(*) FROM information_schema.tables
   WHERE table_schema = DATABASE() AND table_name = 'order_reminder');
SET @v23_sql = IF(@v23_has_order_reminder > 0,
  'DELETE r FROM order_reminder r JOIN rental_order o ON r.order_id = o.id WHERE o.start_at IS NULL',
  'SELECT 1');
PREPARE v23_stmt FROM @v23_sql;
EXECUTE v23_stmt;
DEALLOCATE PREPARE v23_stmt;
DELETE rv FROM order_review rv
  JOIN rental_order o ON rv.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE ra FROM return_appointment ra
  JOIN rental_order o ON ra.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE s FROM settlement s
  JOIN rental_order o ON s.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE uc FROM user_coupon uc
  JOIN rental_order o ON uc.order_id = o.id
 WHERE o.start_at IS NULL;
DELETE t FROM vehicle_transfer t
  JOIN rental_order o ON t.order_id = o.id
 WHERE o.start_at IS NULL;

-- 最后删除自然日旧单主表
DELETE FROM rental_order WHERE start_at IS NULL;
