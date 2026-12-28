import assert from 'node:assert/strict'
import {
  assertPerfDatabase, dbName, env, outputDirectory, sql, userPrefix, validatePrefix, writeJson,
} from './c-common.mjs'

/**
 * 仅供 C 本地预演 NFR23 / P04 的辅助最大档快照，不属于 A/B 的正式 P01/P03 种子交付。
 * 前置：空性能库已启动应用生成演示账号/价格版本，并运行 c-seed.mjs 生成 10,000 个普通用户。
 * 可重复运行：只清理重建 PF 前缀的历史订单，不动演示账号、C 用户和真实业务数据；仅操作隔离 driveflow_perf*。
 */
assertPerfDatabase()
validatePrefix()
const userCount = Number(env.PERF_USERS || 10_000)
const vehicleTarget = Number(env.PERF_LOCAL_VEHICLES || 1000)
const orderTarget = Number(env.PERF_LOCAL_ORDERS || 100_000)
assert.ok(Number.isInteger(userCount) && userCount >= 1 && userCount <= 99_999)
assert.ok(Number.isInteger(vehicleTarget) && vehicleTarget >= 20)
assert.ok(Number.isInteger(orderTarget) && orderTarget >= 1 && orderTarget <= 999_999)
const users = Number(sql(`SELECT COUNT(*) FROM user_account WHERE username REGEXP '^${userPrefix}[0-9]{5}$'
  AND role='USER' AND status='ACTIVE'`))
assert.ok(users >= userCount, '请先运行 c-seed.mjs 准备普通用户')

const digits = '(SELECT 0 AS d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 '
  + 'UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)'
sql(`DROP TABLE IF EXISTS perf_seed_numbers;
CREATE TABLE perf_seed_numbers(n INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO perf_seed_numbers(n)
  SELECT a.d + b.d * 10 + c.d * 100 + e.d * 1000 + f.d * 10000
  FROM ${digits} a CROSS JOIN ${digits} b CROSS JOIN ${digits} c CROSS JOIN ${digits} e CROSS JOIN ${digits} f`)

const existingVehicles = Number(sql('SELECT COUNT(*) FROM vehicle'))
const needVehicles = Math.max(0, vehicleTarget - existingVehicles)
if (needVehicles > 0) {
  sql(`INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
    SELECT CONCAT('PERF-',LPAD(n,4,'0')),
      ELT(MOD(n,3)+1,'远山','逐光','微澜'),
      CONCAT('性能演练车型',LPAD(n,4,'0')),
      ELT(MOD(n,4)+1,'SUV','经济型','舒适型','商务型'),
      5,
      180.00 + MOD(n,20) * 10,
      'LISTED'
    FROM perf_seed_numbers WHERE n < ${needVehicles}`)
}
const vehicleCount = Number(sql('SELECT COUNT(*) FROM vehicle'))
assert.ok(vehicleCount >= vehicleTarget, '车辆容量种子未达标')

sql("DELETE FROM rental_order WHERE order_no LIKE 'PF%'")
const startExpression = 'DATE_SUB(CURDATE(), INTERVAL (MOD(n.n,300) + 10) DAY)'
sql(`INSERT INTO rental_order(created_at,order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
    process_id,vehicle_snapshot,quote_snapshot,rent_amount,overdue_amount)
  SELECT TIMESTAMP(${startExpression}), CONCAT('PF',LPAD(n.n,6,'0')), u.id, v.id, p.id,
    ${startExpression}, DATE_ADD(${startExpression}, INTERVAL 7 DAY), 'SETTLED', NULL,
    JSON_OBJECT('id',v.id,'brand',v.brand,'model',v.model,'dailyPrice',v.daily_price,'status','LISTED'),
    JSON_OBJECT('ruleVersion','1','quoteFingerprint','p04-local-fixture',
      'dailyAmounts',JSON_ARRAY('300.00','300.00','300.00','300.00','300.00','360.00','360.00'),
      'subtotal','2220.00','discount','222.00','total','1998.00','dailyPrice','300.00','minDays',7,'rate','0.90'),
    1998.00, NULL
  FROM perf_seed_numbers n
  JOIN user_account u ON u.username=CONCAT('${userPrefix}',LPAD(MOD(n.n,${userCount}),5,'0'))
  JOIN (SELECT id,brand,model,daily_price,ROW_NUMBER() OVER (ORDER BY id) AS rn FROM vehicle) v
    ON v.rn = MOD(n.n,${vehicleCount}) + 1
  JOIN pricing_version p ON p.version_no = (SELECT MAX(version_no) FROM pricing_version)
  WHERE n.n < ${orderTarget}`)
sql('DROP TABLE perf_seed_numbers')

const stats = sql(`SELECT COUNT(*),COUNT(DISTINCT user_id),COUNT(DISTINCT order_no),
  SUM(status='SETTLED'),MIN(rent_amount),MAX(rent_amount)
  FROM rental_order WHERE order_no LIKE 'PF%'`).split('\t').map(Number)
const perUser = sql(`SELECT MIN(c),MAX(c) FROM (
  SELECT COUNT(*) c FROM rental_order WHERE order_no LIKE 'PF%' GROUP BY user_id) x`).split('\t').map(Number)
const totals = {
  users: Number(sql('SELECT COUNT(*) FROM user_account')),
  vehicleRows: vehicleCount,
  listedVehicles: Number(sql("SELECT COUNT(*) FROM vehicle WHERE status='LISTED'")),
  orderRows: Number(sql('SELECT COUNT(*) FROM rental_order')),
  syntheticHistoricalOrders: stats[0],
  usersWithSyntheticOrders: stats[1],
  distinctSyntheticOrderNumbers: stats[2],
  settledSyntheticOrders: stats[3],
  minRent: stats[4], maxRent: stats[5],
  ordersPerUserMin: perUser[0], ordersPerUserMax: perUser[1],
}
assert.equal(totals.vehicleRows >= vehicleTarget && totals.listedVehicles > 0, true)
assert.equal(stats[0], orderTarget)
assert.equal(stats[1], userCount)
assert.equal(stats[2], orderTarget)
assert.equal(stats[3], orderTarget)
assert.equal(perUser[0], orderTarget / userCount)
assert.equal(perUser[1], orderTarget / userCount)

const result = {
  requirement: 'C 本地 NFR23/P04 预演辅助快照（非正式 P03 种子）',
  database: dbName, note: '仅含本地预演数据，供 C 的稳定性脚本使用；正式最大档应合并 A/B/D 的种子。',
  generatedAt: new Date().toISOString(), requested: { userCount, vehicleTarget, orderTarget }, totals,
}
const output = outputDirectory('c-local-snapshot')
writeJson(output, 'snapshot-summary.json', result)
console.table(totals)
console.log(output)
