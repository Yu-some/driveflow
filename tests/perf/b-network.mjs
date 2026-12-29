// B 线百店造数：100 家门店 × 20 辆 = 2,000 辆车，供 NFR26/NFR27/NFR28/NFR38 与 P07 使用。
// 沿用 tests/perf/lab.mjs 的约定：直连隔离库、mysql 客户端、DB_* / MYSQL 环境变量。
// 直连独立压测库造数：100 家门店、每家 20 辆车，并补逐小时容量与状态历史。
// 只写 perf 库，不改动业务表结构；CLEAN=1 可先清空本脚本造的数据再重建。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'

const env = process.env
const db = env.PERF_DB || 'driveflow_perf_b'
const STORES = Number(env.STORES || 100)
const CARS = Number(env.CARS_PER_STORE || 20)
const PREFIX = env.STORE_PREFIX || '演示'
const PLATE = env.PLATE_PREFIX || 'BN'
const CITIES = ['天津', '北京', '济南', '青岛', '石家庄', '太原', '郑州', '沈阳', '大连', '唐山']
const BRANDS = ['远山', '逐光', '青野', '长风', '浮岛', '星桥']
const CATEGORIES = ['SUV', '舒适型', '经济型', '豪华型']

assert.ok(env.DB_PASSWORD, '需要 DB_PASSWORD')
assert.ok(env.DB_NAME === db, `请把服务指向 ${db}，当前 DB_NAME=${env.DB_NAME}`)

function sql(input) {
  return execFileSync(env.MYSQL || 'mysql', ['--no-defaults', '--default-character-set=utf8mb4',
    '--protocol=TCP', '-h', '127.0.0.1',
    '-P', String(Number(env.DB_PORT)), '-u', env.DB_USER || 'driveflow', '-N', '-B', db], {
    input, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
  }).trim()
}

const name = i => `${PREFIX}${CITIES[i % CITIES.length]}${String(i + 1).padStart(3, '0')}号店`
const quote = v => `'${String(v).replaceAll("'", "''")}'`

const before = Number(sql(`SELECT COUNT(*) FROM store`))
if (before === 0) throw new Error('store 为空，请先让服务跑完 Flyway 迁移')

// 上一次若在 GBK 客户端下写入过中文，门店与车辆名会是乱码，先按车牌和自增范围清掉。
if (env.CLEAN === '1') {
  sql(`
DELETE FROM vehicle_image WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate_no LIKE ${quote(PLATE + '%')});
DELETE FROM vehicle_status_history WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate_no LIKE ${quote(PLATE + '%')});
DELETE FROM vehicle WHERE plate_no LIKE ${quote(PLATE + '%')};
DELETE FROM store_time_slot WHERE store_id IN (SELECT id FROM store WHERE id>=7);
DELETE FROM store WHERE id>=7;
`)
  console.log('已清理上一次的造数数据')
}

// 1. 门店（name 唯一，重复执行时跳过已存在的）
const storeRows = Array.from({ length: STORES }, (_, i) => [
  quote(CITIES[i % CITIES.length]), quote(name(i)),
  quote(`${CITIES[i % CITIES.length]}市演示路 ${i + 1} 号`),
  quote(`022-${String(1000000 + i).padStart(7, '0')}`)
].join(','))
sql('INSERT IGNORE INTO store(city,name,address,phone,open_hour,close_hour) VALUES\n'
  + storeRows.map(r => `(${r},9,18)`).join(',\n') + ';')

// 2. 逐小时接待容量：与门店营业时段 9-18 对齐
sql(`
INSERT INTO store_time_slot(store_id,start_hour,capacity)
SELECT s.id,h.n,3 FROM store s
CROSS JOIN (SELECT 9 n UNION ALL SELECT 10 UNION ALL SELECT 11 UNION ALL SELECT 12 UNION ALL SELECT 13
            UNION ALL SELECT 14 UNION ALL SELECT 15 UNION ALL SELECT 16 UNION ALL SELECT 17) h
WHERE s.name LIKE ${quote(PREFIX + '%')}
ON DUPLICATE KEY UPDATE capacity=VALUES(capacity);
`)

// 3. 车辆：每店 CARS 辆，home_store 与 current_store 同店，状态 18 上架 / 1 维保 / 1 下架
const stores = sql(`SELECT id FROM store WHERE name LIKE ${quote(PREFIX + '%')} ORDER BY id`)
  .split('\n').filter(Boolean)
assert.equal(stores.length, STORES, `门店数 ${stores.length} 与预期 ${STORES} 不符`)

const carRows = []
stores.forEach((storeId, s) => {
  for (let c = 0; c < CARS; c++) {
    const n = s * CARS + c
    const status = c === 0 ? 'MAINTENANCE' : c === 1 ? 'OFFLINE' : 'LISTED'
    carRows.push(`(${quote(`${PLATE}${String(s + 1).padStart(4, '0')}${String(c + 1).padStart(3, '0')}`)},`
      + `${quote(BRANDS[n % BRANDS.length])},${quote(`${BRANDS[n % BRANDS.length]} ${String.fromCharCode(65 + (n % 6))}${n % 9 + 1}`)},`
      + `${quote(CATEGORIES[n % CATEGORIES.length])},${n % 5 === 0 ? 7 : 5},`
      + `${(180 + (n * 7) % 500).toFixed(2)},'${status}',${storeId},${storeId})`)
  }
})
for (let i = 0; i < carRows.length; i += 500) {
  sql('INSERT IGNORE INTO vehicle(plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id) VALUES\n'
    + carRows.slice(i, i + 500).join(',\n') + ';')
}

// 4. 车辆状态历史：与后台新建车辆的写法一致，保证每辆车有一条有效记录
sql(`
INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
SELECT v.id,v.status,NOW(3) FROM vehicle v
LEFT JOIN vehicle_status_history h ON h.vehicle_id=v.id AND h.valid_to IS NULL
WHERE v.plate_no LIKE ${quote(PLATE + '%')} AND h.id IS NULL;
`)

const stats = sql(`SELECT
  (SELECT COUNT(*) FROM store),
  (SELECT COUNT(DISTINCT city) FROM store),
  (SELECT COUNT(*) FROM store_time_slot t JOIN store s ON s.id=t.store_id WHERE s.name LIKE ${quote(PREFIX + '%')}),
  (SELECT COUNT(*) FROM vehicle WHERE plate_no LIKE ${quote(PLATE + '%')}),
  (SELECT COUNT(*) FROM vehicle WHERE plate_no LIKE ${quote(PLATE + '%')} AND status='LISTED'),
  (SELECT COUNT(DISTINCT current_store_id) FROM vehicle WHERE plate_no LIKE ${quote(PLATE + '%')})`)
  .split('\t').map(Number)

console.log(JSON.stringify({
  database: db,
  stores: stats[0], cities: stats[1], slotRows: stats[2],
  vehicles: stats[3], listed: stats[4], storesWithCars: stats[5],
  perStore: CARS
}, null, 2))

// 三类路线样本：同店取还、同城异店、跨城，供 NFR27/NFR28 复算
const sample = sql(`
SELECT a.id,a.city,a.name,b.id,b.city,b.name FROM store a
JOIN store b ON b.id=(SELECT id FROM store WHERE city=a.city ORDER BY id DESC LIMIT 1)
WHERE a.name LIKE ${quote(PREFIX + '%')} ORDER BY a.id LIMIT 1`)
const [fromId, fromCity, fromName, toId, toCity, toName] = sample.split('\t')
console.log(JSON.stringify({
  同店: { pickupStoreId: fromId, returnStoreId: fromId, city: fromCity, store: fromName },
  同城异店: { pickupStoreId: fromId, returnStoreId: toId, city: toCity },
  跨城: { pickupStoreId: fromId, returnStoreId: String(Number(toId) + 1), note: '确认对方城市不同' }
}, null, 2))
