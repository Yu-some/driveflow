// P05 / T14 重启恢复：先造一笔已审批（流程实例在跑）的订单，重启服务后再核对
// 订单状态、流程实例、事件序列与后续取车是否仍可用。
// 用法：node tests/perf/d-restart.mjs create   然后重启服务，再
//       node tests/perf/d-restart.mjs verify

import { spawnSync } from 'node:child_process'
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs'
import { join } from 'node:path'
import { randomUUID } from 'node:crypto'
import assert from 'node:assert'

const env = process.env
const phase = process.argv[2]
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
const SLOT = 30 * 60 * 1000
const slot = Math.ceil((Date.now() + 5 * 60 * 1000) / SLOT) * SLOT
const bj = ms => new Date(ms + 8 * 3600000).toISOString().slice(0, 19) + '+08:00'

async function api(path, token, body, key) {
  const response = await fetch(endpoint(path), {
    method: body ? 'POST' : 'GET', redirect: 'error', signal: AbortSignal.timeout(30000),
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
async function login(username, admin = false) {
  const data = await ok('auth/login', null,
    { username, password: admin ? env.DEMO_ADMIN_PASSWORD : env.DEMO_USER_PASSWORD })
  return data.accessToken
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

const VEHICLE = 3404
const VEHICLE_PENDING = 3405
const PICKUP_STORE = 2
const RETURN_STORE = 5
const statePath = join(env.PERF_OUT || 'server/target/perf-d', 'restart-state.json')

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

function fixture(vehicleId, plate) {
  for (const row of rows(`SELECT id FROM rental_order WHERE vehicle_id=${vehicleId}`)) dropOrder(row[0])
  sql(`DELETE FROM vehicle_transfer WHERE vehicle_id=${vehicleId};
       DELETE FROM vehicle_status_history WHERE vehicle_id=${vehicleId};
       DELETE FROM vehicle WHERE id=${vehicleId};
       INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
         VALUES (${vehicleId},'${plate}','Restart','ModelR','SUV',5,300,'LISTED',${PICKUP_STORE},${PICKUP_STORE});
       INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
         VALUES (${vehicleId},'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY))`)
}

async function create() {
  const u1 = await login('perfuser200')
  const storePickup = await login('perfadmin1', true)

  // A：审批已通过、流程实例已结束，重启后应仍能取车。
  fixture(VEHICLE, 'DRST-001')
  const bookingA = { vehicleId: String(VEHICLE), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const quoteA = await ok('quotes', u1, bookingA)
  const createdA = await ok('orders', u1, { ...bookingA, quoteFingerprint: quoteA.quoteFingerprint })
  await ok(`admin/orders/${createdA.id}/decision`, storePickup, { decision: 'APPROVE' })
  await ok(`orders/${createdA.id}/payments`, u1, { kind: 'INITIAL', orderVersion: createdA.orderVersion })

  // B：只提交不审批，流程停在门店审批任务上，重启后该任务应仍然存在且可继续审批。
  fixture(VEHICLE_PENDING, 'DRST-002')
  const bookingB = { vehicleId: String(VEHICLE_PENDING), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE,
    startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const quoteB = await ok('quotes', u1, bookingB)
  const createdB = await ok('orders', u1, { ...bookingB, quoteFingerprint: quoteB.quoteFingerprint })

  const snapshot = id => {
    const processId = rows(`SELECT COALESCE(process_id,'') FROM rental_order WHERE id=${id}`)[0][0]
    return {
      orderId: id, processId,
      status: rows(`SELECT status FROM rental_order WHERE id=${id}`)[0][0],
      events: rows(`SELECT action FROM order_event WHERE order_id=${id} ORDER BY id`).map(row => row[0]).join(','),
      executions: processId ? scalar(`SELECT COUNT(*) FROM act_ru_execution WHERE PROC_INST_ID_='${processId}'`) : -1,
      tasks: processId ? scalar(`SELECT COUNT(*) FROM act_ru_task WHERE PROC_INST_ID_='${processId}'`) : -1
    }
  }
  const state = { approved: snapshot(createdA.id), pending: snapshot(createdB.id), createdAt: new Date().toISOString() }
  writeFileSync(statePath, JSON.stringify(state, null, 2), 'utf8')
  console.log('created', JSON.stringify(state))
}

async function verify() {
  const state = JSON.parse(readFileSync(statePath, 'utf8'))
  const u1 = await login('perfuser200')
  const storePickup = await login('perfadmin1', true)
  const snapshot = id => {
    const processId = rows(`SELECT COALESCE(process_id,'') FROM rental_order WHERE id=${id}`)[0][0]
    return {
      orderId: id, processId,
      status: rows(`SELECT status FROM rental_order WHERE id=${id}`)[0][0],
      events: rows(`SELECT action FROM order_event WHERE order_id=${id} ORDER BY id`).map(row => row[0]).join(','),
      executions: processId ? scalar(`SELECT COUNT(*) FROM act_ru_execution WHERE PROC_INST_ID_='${processId}'`) : -1,
      tasks: processId ? scalar(`SELECT COUNT(*) FROM act_ru_task WHERE PROC_INST_ID_='${processId}'`) : -1
    }
  }

  const pendingAfter = snapshot(state.pending.orderId)
  const approvedAfter = snapshot(state.approved.orderId)
  console.log('重启后', JSON.stringify({ before: state, pendingAfter, approvedAfter }))
  for (const [before, after, name] of [
    [state.pending, pendingAfter, 'pending'], [state.approved, approvedAfter, 'approved']
  ]) {
    assert.equal(after.status, before.status, name + ' order status must survive restart')
    assert.equal(after.events, before.events, name + ' event log must not change across restart')
    assert.equal(after.tasks, before.tasks, name + ' runtime task count must survive restart')
  }
  // 停在审批任务上的流程重启后应能继续推进。
  await ok(`admin/orders/${state.pending.orderId}/decision`, storePickup, { decision: 'APPROVE' })
  const pendingNow = rows(`SELECT status FROM rental_order WHERE id=${state.pending.orderId}`)[0][0]
  await ok(`orders/${state.pending.orderId}/payments`, u1, { kind: 'INITIAL', orderVersion: 1 })
  console.log('重启后继续审批', JSON.stringify({ orderId: state.pending.orderId, status: pendingNow }))
  assert.equal(pendingNow, 'APPROVED')

  // 重启后继续走主链：取车应当仍然成功，说明流程与业务状态一致。
  const outPhoto = await upload(storePickup, 'restart-out.png')
  const checkedOut = await ok(`admin/orders/${state.approved.orderId}/checkout`, storePickup,
    { mileageKm: 500, condition: '重启后取车', photoIds: [outPhoto], maintenance: false, energyLevel: '90%' })
  const afterCheckout = rows(`SELECT status FROM rental_order WHERE id=${state.approved.orderId}`)[0][0]
  console.log('重启后取车', JSON.stringify({ status: checkedOut.status ?? afterCheckout, checkout: afterCheckout }))
  assert.equal(afterCheckout, 'RENTING')

  writeFileSync(join(env.PERF_OUT || 'server/target/perf-d', 'restart-report.json'), JSON.stringify({
    capturedAt: new Date().toISOString(),
    before: state, pendingAfter, approvedAfter,
    continuedApproval: { orderId: state.pending.orderId, status: pendingNow },
    continuedCheckout: { orderId: state.approved.orderId, status: afterCheckout }
  }, null, 2), 'utf8')
}

const run = phase === 'verify' ? verify : create
run().then(() => process.exit(0)).catch(error => {
  console.error('FAILED:', error.message)
  process.exit(1)
})
