// P02 归集补测：订单取消与过期两项现场复核。
// 取消：下单后本人取消，核对状态、事件、流程待办与车辆是否释放。
// 过期：下单后把取车日期改到昨天，等过期扫描把它判过期，核对状态与待办。
// 只连本机 127.0.0.1 的隔离库（DB_NAME 不能是业务库 driveflow）。

import { spawnSync } from 'node:child_process'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'
import assert from 'node:assert'

const env = process.env
const port = Number(env.PERF_PORT || 18249)
const db = env.DB_NAME || 'driveflow_test'
if (db === 'driveflow') throw new Error('refuse to run against the business database')

const endpoint = path => `http://127.0.0.1:${port}/api/v1/${path}`
const mysqlArgs = ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(env.DB_PORT || 3306),
  '-u', env.DB_USER || 'driveflow', db, '-N', '-B']

function sql(input) {
  const result = spawnSync(env.MYSQL || 'mysql', [...mysqlArgs, '-e', input], {
    input, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
  })
  if (result.status !== 0) throw new Error(result.stderr || 'mysql failed')
  return (result.stdout || '').trim()
}
const rows = input => { const text = sql(input); return text ? text.split(/\r?\n/).map(row => row.split('\t')) : [] }
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
const SLOT = 30 * 60 * 1000
const slot = Math.ceil((Date.now() + 5 * 60 * 1000) / SLOT) * SLOT
const bj = ms => new Date(ms + 8 * 3600000).toISOString().slice(0, 19) + '+08:00'

async function api(path, token, body, key, method) {
  const response = await fetch(endpoint(path), {
    method: method || (body ? 'POST' : 'GET'), redirect: 'error', signal: AbortSignal.timeout(30000),
    headers: { ...(token && { Authorization: 'Bearer ' + token }),
      ...(body && { 'Content-Type': 'application/json', 'Idempotency-Key': key || randomUUID() }) },
    body: body && JSON.stringify(body)
  })
  const text = await response.text()
  let json = {}
  try { json = JSON.parse(text) } catch { json = { code: text.slice(0, 80) } }
  return { status: response.status, code: json.code, message: json.message, data: json.data }
}

async function ok(path, token, body, key) {
  const result = await api(path, token, body, key)
  assert.ok(result.status >= 200 && result.status < 300 && result.code === 'OK',
    `${path} HTTP ${result.status} ${result.code} ${result.message || ''}`)
  return result.data
}

const logins = new Map()
async function login(username, admin = false) {
  const id = username + (admin ? ':admin' : '')
  if (!logins.has(id)) {
    const data = await ok('auth/login', null,
      { username, password: admin ? env.DEMO_ADMIN_PASSWORD : env.DEMO_USER_PASSWORD })
    logins.set(id, data.accessToken)
  }
  return logins.get(id)
}

const VEHICLE_CANCEL = 3409
const VEHICLE_EXPIRE = 3410
const PICKUP_STORE = 2
const RETURN_STORE = 5

function dropOrder(id) {
  sql(`DELETE sp FROM service_request_photo sp JOIN service_request s ON s.id=sp.request_id WHERE s.order_id=${id};
       DELETE FROM service_request WHERE order_id=${id};
       DELETE FROM self_handover WHERE order_id=${id};
       DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id WHERE h.order_id=${id};
       DELETE FROM handover WHERE order_id=${id};
       DELETE FROM settlement WHERE order_id=${id};
       UPDATE payment_entry SET source_entry_id=NULL WHERE order_id=${id};
       DELETE FROM payment_entry WHERE order_id=${id};
       DELETE FROM order_change WHERE order_id=${id};
       DELETE FROM notification WHERE event_id IN (SELECT id FROM order_event WHERE order_id=${id});
       DELETE FROM order_event WHERE order_id=${id};
       DELETE FROM order_reminder WHERE order_id=${id};
       DELETE FROM return_appointment WHERE order_id=${id};
       DELETE FROM order_review WHERE order_id=${id};
       DELETE FROM vehicle_transfer WHERE order_id=${id};
       DELETE FROM rental_order WHERE id=${id}`)
}

function fixture(vehicle) {
  for (const row of rows(`SELECT id FROM rental_order WHERE vehicle_id=${vehicle}`)) dropOrder(row[0])
  sql(`DELETE FROM vehicle_transfer WHERE vehicle_id=${vehicle};
       DELETE FROM vehicle_status_history WHERE vehicle_id=${vehicle};
       DELETE FROM vehicle WHERE id=${vehicle};
       INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
         VALUES (${vehicle},'DP02-${vehicle}','Close','ModelP','SUV',5,300,'LISTED',${PICKUP_STORE},${PICKUP_STORE});
       INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
         VALUES (${vehicle},'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY))`)
}

const steps = []
function record(name, detail) {
  steps.push({ name, ...detail })
  console.log(String(steps.length).padStart(2) + '. ' + name + '  ' + JSON.stringify(detail))
}

async function createOrder(vehicle, u1) {
  fixture(vehicle)
  const booking = { vehicleId: String(vehicle), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const quote = await ok('quotes', u1, booking)
  return ok('orders', u1, { ...booking, quoteFingerprint: quote.quoteFingerprint })
}

const status = id => rows(`SELECT status FROM rental_order WHERE id=${id}`)[0][0]
const events = id => rows(`SELECT action FROM order_event WHERE order_id=${id} ORDER BY id`).map(row => row[0])
const tasks = id => {
  const processId = rows(`SELECT COALESCE(process_id,'') FROM rental_order WHERE id=${id}`)[0][0]
  return processId ? Number(sql(`SELECT COUNT(*) FROM act_ru_task WHERE PROC_INST_ID_='${processId}'`) || 0) : 0
}

async function main() {
  const u1 = await login('perfuser200')
  const storePickup = await login('perfadmin1', true)

  // ---------- 1. 下单后本人取消 ----------
  const cancelled = await createOrder(VEHICLE_CANCEL, u1)
  const beforeTasks = tasks(cancelled.id)
  await ok(`orders/${cancelled.id}/cancel`, u1, { reason: '现场复核：本人取消', simulateRefundFailure: false })
  const cancelStatus = status(cancelled.id)
  const cancelEvents = events(cancelled.id)
  const cancelTasks = tasks(cancelled.id)
  const releasedVehicle = rows(`SELECT status FROM vehicle WHERE id=${VEHICLE_CANCEL}`)[0][0]
  record('本人取消订单', {
    orderId: cancelled.id, statusBefore: 'PENDING', statusAfter: cancelStatus,
    events: cancelEvents.join(','), tasksBefore: beforeTasks, tasksAfter: cancelTasks, vehicleStatus: releasedVehicle
  })
  assert.equal(cancelStatus, 'CANCELLED')
  assert.ok(cancelEvents.includes('CANCEL'), 'cancel event must be logged')
  assert.equal(cancelTasks, 0, 'a cancelled order must have no pending task')
  assert.equal(releasedVehicle, 'LISTED', 'the vehicle must be released after cancellation')

  // 取消后同一车辆可以重新下单，说明占用已释放。
  const rebookBooking = { vehicleId: String(VEHICLE_CANCEL), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const requote = await ok('quotes', u1, rebookBooking)
  const rebooked = await ok('orders', u1, { ...rebookBooking, quoteFingerprint: requote.quoteFingerprint })
  record('取消后同车可再下单', { orderId: rebooked.id, status: status(rebooked.id) })
  assert.equal(status(rebooked.id), 'PENDING')
  await ok(`orders/${rebooked.id}/cancel`, u1, { reason: '现场复核：清理重下单', simulateRefundFailure: false })

  // ---------- 2. 待审订单过期（取车日改到昨天，等过期扫描） ----------
  const expiring = await createOrder(VEHICLE_EXPIRE, u1)
  sql(`SET time_zone='+00:00';
       UPDATE rental_order SET start_at=DATE_SUB(start_at,INTERVAL 1 DAY), end_at=DATE_SUB(end_at,INTERVAL 1 DAY)
        WHERE id=${expiring.id}`)
  const tasksBeforeExpire = tasks(expiring.id)
  let expireStatus = status(expiring.id)
  const deadline = Date.now() + 90000
  while (expireStatus !== 'EXPIRED' && Date.now() < deadline) {
    await new Promise(resolve => setTimeout(resolve, 5000))
    expireStatus = status(expiring.id)
  }
  const expireEvents = events(expiring.id)
  const expireTasks = tasks(expiring.id)
  record('待审订单过期', {
    orderId: expiring.id, statusAfter: expireStatus, events: expireEvents.join(','),
    tasksBefore: tasksBeforeExpire, tasksAfter: expireTasks
  })
  assert.equal(expireStatus, 'EXPIRED', 'order must be expired by the scheduler')
  assert.ok(expireEvents.includes('EXPIRE'), 'expire event must be logged')
  assert.equal(expireTasks, 0, 'an expired order must have no pending task')

  void storePickup
  const outDir = join(env.PERF_OUT || 'server/target/perf-d', 'p02-closeout-' + Date.now())
  mkdirSync(outDir, { recursive: true })
  writeFileSync(join(outDir, 'p02-closeout.json'), JSON.stringify({ at: new Date().toISOString(), steps }, null, 2), 'utf8')
  console.log('\nall steps passed; evidence at ' + outDir)
}

main().then(() => process.exit(0)).catch(error => {
  console.error('FAILED:', error.message)
  process.exit(1)
})
