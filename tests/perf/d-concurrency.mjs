// D 并发一致性证据：同车抢订、幂等重放、并发审批、并发首付、并发还车、并发结算，
// 以及分时单改单并发。每组同时发两个请求，断言恰好一个成功，并用库表核对只落一条记录。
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
const scalar = input => { const text = sql(input); return text ? Number(text.split(/\r?\n/)[0]) : NaN }
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
// 分时单要求起点在未来且落在营业时间内，取明天 10:00（北京时间）作为基准时刻。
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
    `${path} HTTP ${result.status} ${result.code}`)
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

const VEHICLE = 3402
const TIMED_VEHICLE = 3403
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

function fixture(vehicle = VEHICLE) {
  dropOrder(`(SELECT id FROM (SELECT id FROM rental_order WHERE vehicle_id=${vehicle}) t)`)
  sql(`DELETE FROM vehicle_transfer WHERE vehicle_id=${vehicle};
       DELETE FROM vehicle_status_history WHERE vehicle_id=${vehicle};
       DELETE FROM vehicle WHERE id=${vehicle};
       INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
         VALUES (${vehicle},'DCON-00${vehicle % 10}','Concur','ModelC','SUV',5,300,'LISTED',${PICKUP_STORE},${PICKUP_STORE});
       INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
         VALUES (${vehicle},'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY))`)
}

const steps = []
function record(name, detail) {
  steps.push({ name, ...detail })
  console.log(String(steps.length).padStart(2) + '. ' + name + '  ' + JSON.stringify(detail))
}

async function main() {
  const u1 = await login('perfuser200')
  const u2 = await login('perfuser201')
  const storePickup = await login('perfadmin1', true)
  const storeReturn = await login('perfadmin4', true)
  const hq = await login('admin', true)

  fixture()
  const booking = { vehicleId: String(VEHICLE), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }

  // ---------- C1 同车抢订 ----------
  const q1 = await ok('quotes', u1, booking)
  const q2 = await ok('quotes', u2, booking)
  const [c1a, c1b] = await Promise.all([
    api('orders', u1, { ...booking, quoteFingerprint: q1.quoteFingerprint }),
    api('orders', u2, { ...booking, quoteFingerprint: q2.quoteFingerprint })
  ])
  const c1Wins = [c1a, c1b].filter(item => item.status < 300)
  record('同车抢订', {
    a: c1a.status + ' ' + c1a.code, b: c1b.status + ' ' + c1b.code,
    orders: scalar(`SELECT COUNT(*) FROM rental_order WHERE vehicle_id=${VEHICLE}`)
  })
  assert.equal(c1Wins.length, 1, 'exactly one booking must win')
  assert.equal(scalar(`SELECT COUNT(*) FROM rental_order WHERE vehicle_id=${VEHICLE}`), 1)
  const firstOrder = c1Wins[0].data.id
  dropOrder(firstOrder)

  // ---------- C2 幂等重放（同 key 并发下单） ----------
  const q3 = await ok('quotes', u1, booking)
  const sameKey = randomUUID()
  const body = { ...booking, quoteFingerprint: q3.quoteFingerprint }
  const [c2a, c2b] = await Promise.all([
    api('orders', u1, body, sameKey),
    api('orders', u1, body, sameKey)
  ])
  record('幂等重放', {
    a: c2a.status + ' ' + c2a.code + '#' + (c2a.data?.id ?? '-'),
    b: c2b.status + ' ' + c2b.code + '#' + (c2b.data?.id ?? '-'),
    orders: scalar(`SELECT COUNT(*) FROM rental_order WHERE vehicle_id=${VEHICLE}`)
  })
  assert.equal(scalar(`SELECT COUNT(*) FROM rental_order WHERE vehicle_id=${VEHICLE}`), 1, 'replay must not create a second order')
  const order = c2a.data?.id ?? c2b.data?.id
  assert.ok(order, 'replay must return the same order')
  assert.equal(c2a.data?.id ?? c2b.data?.id, order)

  // ---------- C3 并发审批（两管理员同时通过） ----------
  const [c3a, c3b] = await Promise.all([
    api(`admin/orders/${order}/decision`, storePickup, { decision: 'APPROVE' }),
    api(`admin/orders/${order}/decision`, hq, { decision: 'APPROVE' })
  ])
  const c3Wins = [c3a, c3b].filter(item => item.status < 300)
  record('并发审批', {
    a: c3a.status + ' ' + c3a.code, b: c3b.status + ' ' + c3b.code,
    approveEvents: scalar(`SELECT COUNT(*) FROM order_event WHERE order_id=${order} AND action='APPROVE'`),
    status: rows(`SELECT status FROM rental_order WHERE id=${order}`)[0][0]
  })
  assert.equal(c3Wins.length, 1, 'only one approval may succeed')
  assert.equal(scalar(`SELECT COUNT(*) FROM order_event WHERE order_id=${order} AND action='APPROVE'`), 1)

  // ---------- C4 并发首付（同 key 两次） ----------
  const payKey = randomUUID()
  const payBody = { kind: 'INITIAL', orderVersion: 1 }
  const [c4a, c4b] = await Promise.all([
    api(`orders/${order}/payments`, u1, payBody, payKey),
    api(`orders/${order}/payments`, u1, payBody, payKey)
  ])
  record('并发首付', {
    a: c4a.status + ' ' + c4a.code, b: c4b.status + ' ' + c4b.code,
    pay: rows(`SELECT kind,status,COUNT(*),SUM(amount) FROM payment_entry WHERE order_id=${order} AND kind='PAY' GROUP BY kind,status`)
      .map(row => row.join(':')).join(' '),
    freeze: scalar(`SELECT COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='FREEZE' AND status='SUCCESS'`),
    freezeDetail: rows(`SELECT amount,COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='FREEZE' AND status='SUCCESS' GROUP BY amount ORDER BY amount`)
      .map(row => row.join('x')).join(' ')
  })
  assert.ok(c4a.status < 300 && c4b.status < 300, 'both replays of the same key must succeed')
  assert.equal(scalar(`SELECT COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='PAY' AND status='SUCCESS'`), 1)
  assert.equal(scalar(`SELECT COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='FREEZE' AND status='SUCCESS'`), 2)

  // ---------- C6 并发还车（两管理员同时还车） ----------
  const outPhoto = await upload(storePickup, 'con-out.png')
  await ok(`admin/orders/${order}/checkout`, storePickup,
    { mileageKm: 900, condition: '交车车况正常', photoIds: [outPhoto], maintenance: false, energyLevel: '95%' })
  const inPhoto = await upload(storeReturn, 'con-in.png')
  const returnBody = { mileageKm: 1400, condition: '验车正常', photoIds: [inPhoto], maintenance: false, energyLevel: '70%' }
  const [c6a, c6b] = await Promise.all([
    api(`admin/orders/${order}/return`, storeReturn, returnBody),
    api(`admin/orders/${order}/return`, hq, returnBody)
  ])
  const c6Wins = [c6a, c6b].filter(item => item.status < 300)
  record('并发还车', {
    a: c6a.status + ' ' + c6a.code, b: c6b.status + ' ' + c6b.code,
    inHandovers: scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${order} AND kind='IN'`),
    status: rows(`SELECT status FROM rental_order WHERE id=${order}`)[0][0]
  })
  assert.equal(c6Wins.length, 1, 'only one return may succeed')
  assert.equal(scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${order} AND kind='IN'`), 1)

  // ---------- C7 并发结算（两管理员同时结算） ----------
  const [c7a, c7b] = await Promise.all([
    api(`admin/orders/${order}/settle`, storeReturn, {}),
    api(`admin/orders/${order}/settle`, hq, {})
  ])
  const c7Wins = [c7a, c7b].filter(item => item.status < 300)
  record('并发结算', {
    a: c7a.status + ' ' + c7a.code, b: c7b.status + ' ' + c7b.code,
    settlements: scalar(`SELECT COUNT(*) FROM settlement WHERE order_id=${order}`),
    releases: scalar(`SELECT COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='RELEASE' AND status='SUCCESS'`),
    releaseDetail: rows(`SELECT amount,COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='RELEASE' AND status='SUCCESS' GROUP BY amount ORDER BY amount`)
      .map(row => row.join('x')).join(' '),
    status: rows(`SELECT status FROM rental_order WHERE id=${order}`)[0][0]
  })
  assert.equal(c7Wins.length, 1, 'only one settlement may succeed')
  assert.equal(scalar(`SELECT COUNT(*) FROM settlement WHERE order_id=${order}`), 1)
  assert.equal(scalar(`SELECT COUNT(*) FROM payment_entry WHERE order_id=${order} AND kind='RELEASE' AND status='SUCCESS'`), 2)

  // ---------- C5 分时单改单并发（同版本两个续租提交） ----------
  fixture(TIMED_VEHICLE)
  const timedBooking = { vehicleId: String(TIMED_VEHICLE), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const tq = await ok('quotes', u1, timedBooking)
  const timed = await ok('orders', u1, { ...timedBooking, quoteFingerprint: tq.quoteFingerprint })
  await ok(`admin/orders/${timed.id}/decision`, storePickup, { decision: 'APPROVE' })
  await ok(`orders/${timed.id}/payments`, u1, { kind: 'INITIAL', orderVersion: timed.orderVersion })
  // 取车窗口是 [start_at, start_at+2h)；同时起止都要落在半小时边界，所以把起点对齐到当前所在的半小时档。
  sql(`SET time_zone='+00:00';
       UPDATE rental_order SET start_at = DATE_FORMAT(FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP()/1800)*1800), '%Y-%m-%d %H:%i:%s.000')
        WHERE id=${timed.id}`)
  const timedOut = await upload(storePickup, 'con-timed.png')
  await ok(`admin/orders/${timed.id}/checkout`, storePickup,
    { mileageKm: 700, condition: '交车正常', photoIds: [timedOut], maintenance: false, energyLevel: '90%' })
  const extendTarget = { endAt: bj(slot + 72 * 3600000) }
  const cq = await api(`orders/${timed.id}/change-quotes`, u1, { kind: 'EXTEND', target: extendTarget })
  assert.ok(cq.status < 300, 'extend quote failed: ' + cq.code + ' ' + (cq.message || ''))
  const fingerprint = cq.data.proposedQuote?.quoteFingerprint
  assert.ok(fingerprint, 'extend quote must return a fingerprint')
  const changeBody = { kind: 'EXTEND', target: extendTarget, orderVersion: timed.orderVersion, quoteFingerprint: fingerprint }
  const [c5a, c5b] = await Promise.all([
    api(`orders/${timed.id}/changes`, u1, changeBody),
    api(`orders/${timed.id}/changes`, u1, changeBody)
  ])
  const c5Wins = [c5a, c5b].filter(item => item.status < 300)
  record('改单并发', {
    a: c5a.status + ' ' + c5a.code, b: c5b.status + ' ' + c5b.code,
    changes: scalar(`SELECT COUNT(*) FROM order_change WHERE order_id=${timed.id}`),
    orderVersion: scalar(`SELECT order_version FROM rental_order WHERE id=${timed.id}`)
  })
  assert.equal(c5Wins.length, 1, 'only one change may be submitted')
  assert.equal(scalar(`SELECT COUNT(*) FROM order_change WHERE order_id=${timed.id}`), 1)

  const outDir = join(env.PERF_OUT || 'server/target/perf-d', 'concurrency-' + Date.now())
  mkdirSync(outDir, { recursive: true })
  writeFileSync(join(outDir, 'concurrency.json'), JSON.stringify({ steps, at: new Date().toISOString() }, null, 2), 'utf8')
  console.log('\nall steps passed; evidence at ' + outDir)
}

main().then(() => process.exit(0)).catch(error => {
  console.error('\nFAILED:', error.message)
  console.error(JSON.stringify(steps, null, 2))
  process.exit(1)
})
