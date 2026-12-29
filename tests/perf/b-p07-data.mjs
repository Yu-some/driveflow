// P07 请求数据：从 driveflow_perf_b 选一辆天津店车，生成同店 / 同城异店 / 跨城三组报价与检索参数。
// 输出 p07-requests.tsv，供 b-p07.jmx 的 CSVDataSet 使用。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { writeFileSync } from 'node:fs'

const env = process.env
const db = env.PERF_DB || 'driveflow_perf_b'
const port = Number(env.PERF_PORT || 8089)
assert.ok(env.DB_PASSWORD, '需要 DB_PASSWORD')
assert.equal(env.DB_NAME, db, `服务需指向 ${db}`)

const sql = input => execFileSync(env.MYSQL || 'mysql', ['--no-defaults', '--default-character-set=utf8mb4',
  '--protocol=TCP', '-h', '127.0.0.1',
  '-P', String(Number(env.DB_PORT)), '-u', env.DB_USER || 'driveflow', '-N', '-B', db], {
  input, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
}).trim()

const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
const start = day(1)
const end = day(8)

// 取车门店：演示数据里车辆最多的城市；同城异店取同城另一家，跨城取别的城市一家。
const [pickup, pickupCity] = sql(`
  SELECT v.current_store_id,s.city FROM vehicle v JOIN store s ON s.id=v.current_store_id
  WHERE v.status='LISTED' GROUP BY v.current_store_id,s.city ORDER BY COUNT(*) DESC, v.current_store_id LIMIT 1`)
  .split('\t')
const retCity = sql(`SELECT id FROM store WHERE city='${pickupCity}' AND id<>${pickup} ORDER BY id LIMIT 1`)
const retCross = sql(`SELECT id FROM store WHERE city<>'${pickupCity}' ORDER BY id LIMIT 1`)
const vehicle = sql(`SELECT id FROM vehicle WHERE current_store_id=${pickup} AND status='LISTED' ORDER BY id LIMIT 1`)
assert.ok(pickup && retCity && retCross && vehicle, '选不到门店或车辆，请先执行 b-network.mjs')

const login = await fetch(`http://127.0.0.1:${port}/api/v1/auth/login`, {
  method: 'POST', headers: { 'content-type': 'application/json' },
  body: JSON.stringify({ username: env.PERF_USER || 'driver', password: env.DEMO_USER_PASSWORD })
}).then(r => r.json())
assert.equal(login.code, 'OK', '演示用户登录失败，检查 DEMO_USER_PASSWORD')
const token = login.data.accessToken

const body = returnStoreId => JSON.stringify({
  vehicleId: String(vehicle), startDate: start, endDate: end,
  pickupStoreId: Number(pickup), returnStoreId: Number(returnStoreId)
})

// 先各打一次，确认三类路线都能出报价，再交给 JMeter
for (const [label, ret] of [['同店', pickup], ['同城异店', retCity], ['跨城', retCross]]) {
  const res = await fetch(`http://127.0.0.1:${port}/api/v1/quotes`, {
    method: 'POST', headers: { 'content-type': 'application/json', authorization: 'Bearer ' + token },
    body: body(ret)
  }).then(r => r.json())
  assert.equal(res.code, 'OK', `${label} 报价失败 ${JSON.stringify(res).slice(0, 200)}`)
  console.log(`${label} 合计 ${res.data.total} 服务费 ${res.data.relocationFee ?? '-'} 指纹 ${String(res.data.quoteFingerprint).slice(0, 12)}…`)
}

const row = [token, start, end, pickup, retCity, retCross, vehicle,
  body(pickup), body(retCity), body(retCross)].join('\t')
writeFileSync(new URL('./p07-requests.tsv', import.meta.url), row + '\n')
console.log(JSON.stringify({ pickup, pickupCity, retCity, retCross, vehicle, start, end, rows: 1 }, null, 2))
