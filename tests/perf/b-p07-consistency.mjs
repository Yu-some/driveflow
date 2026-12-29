// 日历与提交结果一致性：同一辆车、同一租期，
// 日历显示可用 → 下单成功 → 日历转为不可用 → 同段重复下单被拒。
// 使用远期窗口（第 30–33 天），与 P07 压测用的第 1–8 天错开。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'

const env = process.env
const db = env.PERF_DB || 'driveflow_perf_b'
const port = Number(env.PERF_PORT || 8089)
const base = `http://127.0.0.1:${port}/api/v1`
assert.ok(env.DB_PASSWORD, '需要 DB_PASSWORD')
assert.equal(env.DB_NAME, db, `服务需指向 ${db}`)

const sql = input => execFileSync(env.MYSQL || 'mysql', ['--no-defaults', '--default-character-set=utf8mb4',
  '--protocol=TCP', '-h', '127.0.0.1', '-P', String(Number(env.DB_PORT)),
  '-u', env.DB_USER || 'driveflow', '-N', '-B', db], {
  input, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
}).trim()

const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
const start = day(30)
const end = day(33)

// 取车最多的店里，挑一辆在该窗口没有任何订单、且状态为上架的车
const picked = sql(`
  SELECT v.id, v.current_store_id FROM vehicle v
  WHERE v.status='LISTED'
    AND v.current_store_id=(SELECT current_store_id FROM vehicle WHERE status='LISTED'
        GROUP BY current_store_id ORDER BY COUNT(*) DESC, current_store_id LIMIT 1)
    AND NOT EXISTS (SELECT 1 FROM rental_order o WHERE o.vehicle_id=v.id
        AND o.start_date<=DATE '${end}' AND o.end_date>=DATE '${start}')
  ORDER BY v.id DESC LIMIT 1`).split('\t')
const vehicle = picked[0]
const store = picked[1]
assert.ok(vehicle && store, '找不到空闲车辆，可能上次一致性校验留下的订单没清')

const login = await fetch(`${base}/auth/login`, {
  method: 'POST', headers: { 'content-type': 'application/json' },
  body: JSON.stringify({ username: env.PERF_USER || 'driver', password: env.DEMO_USER_PASSWORD })
}).then(r => r.json())
assert.equal(login.code, 'OK', '演示用户登录失败，检查 DEMO_USER_PASSWORD')
const token = login.data.accessToken
const auth = { authorization: 'Bearer ' + token }

const calendar = () => fetch(`${base}/vehicles/${vehicle}/calendar?startDate=${start}&endDate=${end}`
  + `&pickupStoreId=${store}&returnStoreId=${store}`, { headers: auth }).then(r => r.json())

// 1. 下单前，窗口内每天都应可用
const before = await calendar()
assert.equal(before.code, 'OK', `日历查询失败 ${JSON.stringify(before).slice(0, 200)}`)
const open = before.data.filter(d => d.available).length
assert.equal(open, before.data.length, `下单前日历应全可用，实际 ${open}/${before.data.length}`)
console.log(`1) 下单前日历 ${start}~${end} 全可用（${before.data.length} 天）`)

// 2. 报价后下单
const dates = { vehicleId: String(vehicle), startDate: start, endDate: end,
  pickupStoreId: Number(store), returnStoreId: Number(store) }
const quote = await fetch(`${base}/quotes`, {
  method: 'POST', headers: { 'content-type': 'application/json', ...auth }, body: JSON.stringify(dates)
}).then(r => r.json())
assert.equal(quote.code, 'OK', `报价失败 ${JSON.stringify(quote).slice(0, 200)}`)

const book = await fetch(`${base}/orders`, {
  method: 'POST',
  headers: { 'content-type': 'application/json', 'Idempotency-Key': randomUUID(), ...auth },
  body: JSON.stringify({ ...dates, quoteFingerprint: quote.data.quoteFingerprint })
})
const booked = await book.json()
assert.equal(booked.code, 'OK', `下单失败 ${JSON.stringify(booked).slice(0, 300)}`)
console.log(`2) 下单成功 ${booked.data.orderNo}，合计 ${booked.data.total}`)

// 3. 下单后，窗口内每天都应变为不可用
const after = await calendar()
assert.equal(after.code, 'OK')
const busy = after.data.filter(d => !d.available).length
assert.equal(busy, after.data.length, `下单后日历应全不可用，实际 ${busy}/${after.data.length} 不可用`)
console.log(`3) 下单后日历 ${start}~${end} 全不可用（${after.data.length} 天）`)

// 4. 同段重复下单应被拒
const dupRes = await fetch(`${base}/orders`, {
  method: 'POST',
  headers: { 'content-type': 'application/json', 'Idempotency-Key': randomUUID(), ...auth },
  body: JSON.stringify({ ...dates, quoteFingerprint: quote.data.quoteFingerprint })
})
const dup = await dupRes.json()
assert.notEqual(dupRes.status, 201, `重复下单不应成功，实际 ${dupRes.status}`)
console.log(`4) 重复下单被拒 HTTP ${dupRes.status} ${dup.code}`)

console.log('\n日历与提交结果一致：可用→下单成功→不可用→重复下单被拒')
