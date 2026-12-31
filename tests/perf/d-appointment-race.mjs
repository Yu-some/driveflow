// P08 还车预约抢位与改约并发：验证同一还车时段只剩 1 个余位时，
// 两个订单同时预约只有 1 个成功；同一订单并发改约到同一目标时段也只有 1 个生效。
// 只连本机 127.0.0.1 的隔离库（DB_NAME 不能是业务库 driveflow）。
// 时段容量会临时改成 1，跑完在 finally 里还原成原值。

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
const scalar = input => { const text = sql(input); return text ? Number(text.split(/\r?\n/)[0]) : NaN }
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
const slot = Date.parse(day(1) + 'T10:00:00+08:00')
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

const TINY_PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=', 'base64')
async function upload(token, name) {
  const form = new FormData()
  form.append('scope', 'HANDOVER')
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch(endpoint('files'), { method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form })
  const result = await response.json()
  assert.equal(response.status, 201, 'upload HTTP ' + response.status + ' ' + result.code)
  return result.data.id
}

const VEHICLE_A = 3407
const VEHICLE_B = 3408
const PICKUP_STORE = 2
const RETURN_STORE = 5
const TARGET_DATE = day(1)
const HOUR_A = 11
const HOUR_B = 12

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
         VALUES (${vehicle},'DAPR-${vehicle}','Appoint','ModelA','SUV',5,300,'LISTED',${PICKUP_STORE},${PICKUP_STORE});
       INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
         VALUES (${vehicle},'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY))`)
}

const steps = []
function record(name, detail) {
  steps.push({ name, ...detail })
  console.log(String(steps.length).padStart(2) + '. ' + name + '  ' + JSON.stringify(detail))
}

// 分时单：明天 10:00 起租两天，然后取车把订单推进到 RENTING。
async function rentingTimedOrder(vehicle, u1, storePickup) {
  fixture(vehicle)
  const booking = { vehicleId: String(vehicle), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const quote = await ok('quotes', u1, booking)
  const created = await ok('orders', u1, { ...booking, quoteFingerprint: quote.quoteFingerprint })
  await ok(`admin/orders/${created.id}/decision`, storePickup, { decision: 'APPROVE' })
  await ok(`orders/${created.id}/payments`, u1, { kind: 'INITIAL', orderVersion: created.orderVersion })
  // 取车窗口是 [start_at, start_at+2h) 且起止都要落在半小时边界，把起点对齐到当前半小时档。
  sql(`SET time_zone='+00:00';
       UPDATE rental_order SET start_at = DATE_FORMAT(FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP()/1800)*1800), '%Y-%m-%d %H:%i:%s.000')
        WHERE id=${created.id}`)
  const photo = await upload(storePickup, `apr-${vehicle}.png`)
  await ok(`admin/orders/${created.id}/checkout`, storePickup,
    { mileageKm: 300, condition: '预约并发夹具取车', photoIds: [photo], maintenance: false, energyLevel: '90%' })
  return created.id
}

async function main() {
  const u1 = await login('perfuser200')
  const u2 = await login('perfuser201')
  const storePickup = await login('perfadmin1', true)
  const storeReturn = await login('perfadmin4', true)

  const capacityA = scalar(`SELECT capacity FROM store_time_slot WHERE store_id=${RETURN_STORE} AND start_hour=${HOUR_A}`)
  const capacityB = scalar(`SELECT capacity FROM store_time_slot WHERE store_id=${RETURN_STORE} AND start_hour=${HOUR_B}`)
  assert.ok(Number.isFinite(capacityA) && Number.isFinite(capacityB), '门店 5 缺少目标时段模板')
  sql(`UPDATE store_time_slot SET capacity=1 WHERE store_id=${RETURN_STORE} AND start_hour IN (${HOUR_A},${HOUR_B})`)

  try {
    const orderA = await rentingTimedOrder(VEHICLE_A, u1, storePickup)
    const orderB = await rentingTimedOrder(VEHICLE_B, u2, storePickup)
    const feeA = (await ok(`orders/${orderA}/return-slots?storeId=${RETURN_STORE}&date=${TARGET_DATE}`, u1)).fee
    const feeB = (await ok(`orders/${orderB}/return-slots?storeId=${RETURN_STORE}&date=${TARGET_DATE}`, u2)).fee

    // ---------- 1. 两笔订单同时抢同一个只剩 1 位的还车时段 ----------
    const request = (fee) => ({ storeId: RETURN_STORE, date: TARGET_DATE, hour: HOUR_A,
      abnormal: false, note: '并发抢位', fee })
    const [r1a, r1b] = await Promise.all([
      api(`orders/${orderA}/return-appointments`, u1, request(feeA)),
      api(`orders/${orderB}/return-appointments`, u2, request(feeB))
    ])
    const wins1 = [r1a, r1b].filter(item => item.status < 300)
    const occupied = scalar(`SELECT COUNT(DISTINCT order_id) FROM return_appointment
                              WHERE store_id=${RETURN_STORE} AND appointment_date='${TARGET_DATE}'
                                AND start_hour=${HOUR_A} AND status IN ('PENDING','APPROVED')`)
    record('还车时段抢位', {
      a: r1a.status + ' ' + r1a.code, b: r1b.status + ' ' + r1b.code,
      occupiedOrders: occupied, capacity: 1
    })
    assert.equal(wins1.length, 1, 'exactly one appointment must win the last seat')
    assert.equal(occupied, 1, 'only one active appointment may hold the seat')

    // 取胜的订单与失败方，用于下一步改约。
    const winnerUser = wins1[0] === r1a ? u1 : u2
    const winnerOrder = wins1[0] === r1a ? orderA : orderB
    const winnerFee = wins1[0] === r1a ? feeA : feeB
    const currentId = scalar(`SELECT MAX(id) FROM return_appointment WHERE order_id=${winnerOrder} AND status='PENDING'`)

    // ---------- 2. 同一订单并发改约到另一个只剩 1 位的时段 ----------
    const moveBody = { storeId: RETURN_STORE, date: TARGET_DATE, hour: HOUR_B,
      abnormal: false, note: '并发改约', fee: winnerFee, previousId: currentId }
    const [r2a, r2b] = await Promise.all([
      api(`orders/${winnerOrder}/return-appointments`, winnerUser, moveBody),
      api(`orders/${winnerOrder}/return-appointments`, winnerUser, moveBody)
    ])
    const wins2 = [r2a, r2b].filter(item => item.status < 300)
    const moved = scalar(`SELECT COUNT(*) FROM return_appointment
                           WHERE order_id=${winnerOrder} AND appointment_date='${TARGET_DATE}'
                             AND start_hour=${HOUR_B} AND status IN ('PENDING','APPROVED')`)
    const oldStatus = rows(`SELECT status FROM return_appointment WHERE id=${currentId}`)[0][0]
    record('同单并发改约', {
      a: r2a.status + ' ' + r2a.code, b: r2b.status + ' ' + r2b.code,
      targetAppointments: moved, previousStatus: oldStatus
    })
    assert.equal(wins2.length, 1, 'exactly one rebooking may win the target slot')
    assert.equal(moved, 1, 'only one active appointment may exist on the target slot')
    assert.equal(oldStatus, 'CANCELLED', 'the previous appointment must be released')

    // ---------- 3. 门店复核改约后的预约，确认抢位结果可继续推进 ----------
    const approved = await ok(`admin/orders/${winnerOrder}/return-appointments/${scalar(`SELECT MAX(id) FROM return_appointment WHERE order_id=${winnerOrder} AND status='PENDING'`)}/decision`,
      storeReturn, { decision: 'APPROVE', reason: '' })
    const finalStatus = rows(`SELECT status FROM return_appointment WHERE order_id=${winnerOrder}
                               AND appointment_date='${TARGET_DATE}' AND start_hour=${HOUR_B}`)[0]
    const orderStatus = rows(`SELECT status FROM rental_order WHERE id=${winnerOrder}`)[0][0]
    record('改约后门店确认', {
      orderStatus, appointmentStatus: finalStatus ? finalStatus[0] : null,
      responseStatus: approved.status ?? null
    })
    assert.equal(orderStatus, 'RENTING', 'approving a return appointment must not change the order status')
    assert.equal(finalStatus[0], 'APPROVED')

    const outDir = join(env.PERF_OUT || 'server/target/perf-d', 'appointment-race-' + Date.now())
    mkdirSync(outDir, { recursive: true })
    writeFileSync(join(outDir, 'appointment-race.json'), JSON.stringify({
      at: new Date().toISOString(), date: TARGET_DATE, capacity: { [HOUR_A]: capacityA, [HOUR_B]: capacityB },
      originCapacity: { [HOUR_A]: capacityA, [HOUR_B]: capacityB }, steps
    }, null, 2), 'utf8')
    console.log('\nall steps passed; evidence at ' + outDir)
  } finally {
    sql(`UPDATE store_time_slot SET capacity=${capacityA} WHERE store_id=${RETURN_STORE} AND start_hour=${HOUR_A};
         UPDATE store_time_slot SET capacity=${capacityB} WHERE store_id=${RETURN_STORE} AND start_hour=${HOUR_B}`)
    console.log('门店 5 时段容量已还原：' + HOUR_A + '=' + capacityA + '，' + HOUR_B + '=' + capacityB)
  }
}

main().then(() => process.exit(0)).catch(error => {
  console.error('FAILED:', error.message)
  process.exit(1)
})
