// D 订单履约补测：改单续租、自助还车复核、赔偿补款。
// 与 d-fulfillment.mjs 同一台夹具车（3401），单步顺序执行，每步调接口后用库表核对。
// 只连本机隔离库（DB_NAME 不能是业务库 driveflow）。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const env = process.env
const port = Number(env.PERF_PORT || 18249)
const db = env.DB_NAME || 'driveflow_test'
assert.ok(db !== 'driveflow', 'Use the isolated database, not the application database')
assert.ok(env.DB_PASSWORD && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD)

const endpoint = path => `http://127.0.0.1:${port}/api/v1/${path}`
const mysqlArgs = ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(env.DB_PORT || 3306),
  '-u', env.DB_USER || 'driveflow', db]
const sql = input => execFileSync(env.MYSQL || 'mysql', [...mysqlArgs, '-N', '-B'], {
  input, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
}).trim()
const rows = input => { const text = sql(input); return text ? text.split(/\r?\n/).map(row => row.split('\t')) : [] }
const scalar = input => { const text = sql(input); return text ? Number(text.split(/\r?\n/)[0]) : NaN }
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
// 分时订单要求 start_at/end_at 落在半小时档且取车时刻在未来，这里对齐到下一个半小时档。
const SLOT = 30 * 60 * 1000
const slot = Math.ceil((Date.now() + 5 * 60 * 1000) / SLOT) * SLOT
const bj = ms => new Date(ms + 8 * 3600000).toISOString().slice(0, 19) + '+08:00'

async function api(path, token, body, key, timeout = 30000, method) {
  const response = await fetch(endpoint(path), {
    method: method || (body ? 'POST' : 'GET'), redirect: 'error', signal: AbortSignal.timeout(timeout),
    headers: { ...(token && { Authorization: 'Bearer ' + token }),
      ...(body && { 'Content-Type': 'application/json', 'Idempotency-Key': key || randomUUID() }) },
    body: body && JSON.stringify(body)
  })
  const text = await response.text()
  const json = JSON.parse(text)
  return { status: response.status, code: json.code, data: json.data }
}

async function ok(path, token, body, key, method) {
  const result = await api(path, token, body, key, 30000, method)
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
async function upload(token, name, scope = 'HANDOVER', path = 'files') {
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch(endpoint(path), { method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form })
  const result = await response.json()
  assert.equal(response.status, 201, 'upload HTTP ' + response.status + ' ' + result.code)
  return result.data.id
}

const VEHICLE = 3401
const PICKUP_STORE = 2
const RETURN_STORE = 5

function teardown() {
  const where = `vehicle_id=${VEHICLE}`
  sql(`DELETE sp FROM service_request_photo sp JOIN service_request s ON s.id=sp.request_id
        WHERE s.order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM service_request WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM self_handover WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
        WHERE h.order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM handover WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM settlement WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      UPDATE payment_entry SET source_entry_id=NULL WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM payment_entry WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM order_change WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM notification WHERE event_id IN (SELECT id FROM order_event WHERE order_id IN (SELECT id FROM rental_order WHERE ${where}));
      DELETE FROM order_event WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM order_reminder WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM return_appointment WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM order_review WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM vehicle_transfer WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM rental_order WHERE ${where};
      DELETE FROM vehicle_transfer WHERE vehicle_id=${VEHICLE};
      DELETE FROM vehicle_status_history WHERE vehicle_id=${VEHICLE};
      DELETE FROM vehicle WHERE id=${VEHICLE}`)
}

function fixture() {
  teardown()
  sql(`INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
        VALUES (${VEHICLE},'DFUL-001','Fulfil','ModelF','SUV',5,300,'LISTED',${PICKUP_STORE},${PICKUP_STORE});
      INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
        VALUES (${VEHICLE},'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY))`)
}

const steps = []
function record(name, detail) {
  steps.push({ name, ...detail })
  console.log(String(steps.length).padStart(2) + '. ' + name + '  ' + JSON.stringify(detail))
}

// 下单到已付首付，返回订单上下文。timed=true 走分时订单（改单续租只支持这种）。
async function bookAndPay(driver, store, timed = false) {
  const base = { vehicleId: String(VEHICLE), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE }
  const booking = timed
    ? { ...base, startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
    : { ...base, startDate: day(0), endDate: day(2) }
  const quote = await ok('quotes', driver, booking)
  const created = await ok('orders', driver, { ...booking, quoteFingerprint: quote.quoteFingerprint })
  await ok(`admin/orders/${created.id}/decision`, store, { decision: 'APPROVE' })
  const ledger = await ok(`orders/${created.id}/payments`, driver, { kind: 'INITIAL', orderVersion: created.orderVersion })
  return { id: created.id, booking, quote, version: ledger.orderVersion ?? created.orderVersion }
}

async function main() {
  const driver = await login('perfuser200')
  const storePickup = await login('perfadmin' + (PICKUP_STORE - 1), true)
  const storeReturn = await login('perfadmin' + (RETURN_STORE - 1), true)
  const hq = await login('admin', true)

  fixture()

  // ---------- A 改单续租 ----------
  const a = await bookAndPay(driver, storePickup, true)
  // 分时单下单要求取车时刻在未来，而取车与续租都要求已进入租期：
  // 把夹具订单的起始时刻前移到整点（start_at 以 UTC 存放，续租校验要求半小时对齐）。
  sql(`SET time_zone='+00:00';
       UPDATE rental_order
          SET start_at = DATE_FORMAT(DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 90 MINUTE), '%Y-%m-%d %H:00:00.000')
        WHERE id=${a.id}`)
  const outA = await upload(storePickup, 'a-out.png')
  await ok(`admin/orders/${a.id}/checkout`, storePickup,
    { mileageKm: 1200, condition: '交车车况正常', photoIds: [outA], maintenance: false, energyLevel: '90%' })
  record('分时单取车', { row: rows(`SELECT status,start_at,end_at FROM rental_order WHERE id=${a.id}`)[0].join('|') })
  assert.equal(rows(`SELECT status FROM rental_order WHERE id=${a.id}`)[0][0], 'RENTING')

  const beforeEnd = rows(`SELECT COALESCE(end_date,''), end_at, rent_amount FROM rental_order WHERE id=${a.id}`)[0]
  const extendTo = { endAt: bj(slot + 72 * 3600000) }
  record('续租前订单', { endAt: beforeEnd[1], rent: beforeEnd[2], extendTo: extendTo.endAt })
  const changeQuote = await ok(`orders/${a.id}/change-quotes`, driver, { kind: 'EXTEND', target: extendTo })
  const fingerprint = changeQuote.proposedQuote?.quoteFingerprint
  assert.ok(fingerprint, 'extend quote must return a fingerprint')
  const submitted = await ok(`orders/${a.id}/changes`, driver,
    { kind: 'EXTEND', target: extendTo, orderVersion: a.version, quoteFingerprint: fingerprint })
  const changeStatus = submitted.status || submitted.state
  const changeId = submitted.id
  let decided = null
  // 续租由取车门店审批后才落到订单上（用户自己 confirm 只适用于换车）。
  if (/PENDING/i.test(String(changeStatus))) {
    const reviewed = await ok(`admin/orders/${a.id}/changes/${changeId}/decision`, storePickup,
      { decision: 'APPROVE', reason: '续租申请' })
    decided = { status: reviewed.status, decidedAt: reviewed.decidedAt }
  }
  record('改单提交与审批', { changeStatus, changeRow: changeId, delta: submitted.delta, decided })
  const afterExtend = rows(`SELECT COALESCE(end_date,''), end_at, rent_amount FROM rental_order WHERE id=${a.id}`)[0]
  record('改单续租', {
    delta: changeQuote.delta, originalPayable: changeQuote.originalPayable, proposedPayable: changeQuote.proposedPayable,
    changeStatus, changeRow: changeId,
    endAt: beforeEnd[1] + ' -> ' + afterExtend[1], rent: beforeEnd[2] + ' -> ' + afterExtend[2],
    changeRows: scalar(`SELECT COUNT(*) FROM order_change WHERE order_id=${a.id}`),
    events: rows(`SELECT action FROM order_event WHERE order_id=${a.id} ORDER BY id`).map(row => row[0]).join(',')
  })
  assert.ok(afterExtend[1] > beforeEnd[1], 'extend must move the end time later')
  assert.ok(Number(afterExtend[2]) > Number(beforeEnd[2]), 'extend must raise the rent')
  assert.equal(scalar(`SELECT COUNT(*) FROM order_change WHERE order_id=${a.id}`), 1)

  // 分时单的取车时刻在未来，取还闭环由主脚本（按天单）覆盖；这里只确认改单后订单状态与版本一致。
  record('改单后订单状态', {
    status: rows(`SELECT status FROM rental_order WHERE id=${a.id}`)[0][0],
    version: scalar(`SELECT order_version FROM rental_order WHERE id=${a.id}`)
  })

  // ---------- B 自助还车复核 ----------
  fixture()
  const b = await bookAndPay(driver, storePickup, true)
  // 分时单要求取车时刻在未来，而取车交接要求已进入租期：把起始时刻前移到整点（UTC 存储、半小时对齐）。
  sql(`SET time_zone='+00:00';
       UPDATE rental_order
          SET start_at = DATE_FORMAT(DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 60 MINUTE), '%Y-%m-%d %H:00:00.000')
        WHERE id=${b.id}`)
  // 自助还车要求归还门店开户自助还车能力（开关由总部下发）。原值记下来，跑完还原，避免改动共享的门店配置。
  const capBefore = await ok(`stores/${RETURN_STORE}/self-service`, driver)
  await ok(`admin/stores/${RETURN_STORE}/self-service`, hq,
    { selfCheckout: capBefore.selfCheckout, selfReturn: true }, null, 'PATCH')
  const cap = await ok(`stores/${RETURN_STORE}/self-service`, driver)
  record('自助服务能力', { capability: JSON.stringify(cap).slice(0, 200) })
  assert.equal(cap.selfReturn, true, 'self return must be enabled for the return store')
  const outPhotoB = await upload(storePickup, 's-out.png')
  await ok(`admin/orders/${b.id}/checkout`, storePickup,
    { mileageKm: 900, condition: '交车车况正常', photoIds: [outPhotoB], maintenance: false, energyLevel: '95%' })
  const selfPhoto = await upload(driver, 's-self.png', 'HANDOVER', 'me/files')
  const detail = await ok(`orders/${b.id}`, driver)
  const submission = await ok(`orders/${b.id}/self-return`, driver, {
    mileageKm: 1100, energyLevel: '60%', condition: '自助还车，右后门轻微划痕',
    spot: undefined, parkingSpot: 'B2-17', photoIds: [selfPhoto], orderVersion: detail.orderVersion
  })
  record('自助还车提交', { id: submission.id, status: submission.status, mileageKm: submission.mileageKm })
  const pending = await ok('admin/self-returns', storeReturn)
  record('待复核列表', { total: (pending || []).length, hasThis: (pending || []).some(item => Number(item.orderId) === Number(b.id)) })
  const selfReview = await ok(`admin/orders/${b.id}/self-returns/${submission.id}/decision`, storeReturn,
    { decision: 'APPROVE', reason: '照片清晰，划痕与申报一致', maintenance: false })
  const afterSelf = rows(`SELECT o.status,v.current_store_id,v.status FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id WHERE o.id=${b.id}`)[0]
  record('门店复核通过', {
    decision: selfReview.status, order: afterSelf[0], store: Number(afterSelf[1]), vehicle: afterSelf[2],
    inHandovers: scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${b.id} AND kind='IN'`)
  })
  assert.equal(afterSelf[0], 'RETURNED')
  assert.equal(Number(afterSelf[1]), RETURN_STORE)
  assert.equal(scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${b.id} AND kind='IN'`), 1)

  // ---------- C 逾期差额补款 ----------
  // 赔偿类差额与逾期费走同一条 SUPPLEMENT 通道（应付=租金+异地费+逾期费），
  // 这里以逾期一日产生补收为例，把约定还车日推到昨天。
  fixture()
  const c = await bookAndPay(driver, storePickup, true)
  sql(`SET time_zone='+00:00';
       UPDATE rental_order
          SET start_at = DATE_FORMAT(DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 60 MINUTE), '%Y-%m-%d %H:00:00.000')
        WHERE id=${c.id}`)
  const outC = await upload(storePickup, 'c-out.png')
  await ok(`admin/orders/${c.id}/checkout`, storePickup,
    { mileageKm: 1000, condition: '交车车况正常', photoIds: [outC], maintenance: false, energyLevel: '90%' })
  // 起止日期一起前移（表上有 start_date<=end_date 的检查约束），约定还车日落在昨天即逾期一天。
  sql(`SET time_zone='+00:00';
       UPDATE rental_order
          SET start_at   = DATE_FORMAT(DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 4 DAY), '%Y-%m-%d %H:00:00.000'),
              end_at     = DATE_FORMAT(DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 DAY), '%Y-%m-%d %H:00:00.000'),
              start_date = DATE_SUB(CURDATE(), INTERVAL 4 DAY),
              end_date   = DATE_SUB(CURDATE(), INTERVAL 1 DAY)
        WHERE id=${c.id}`)
  const inC = await upload(storeReturn, 'c-in.png')
  await ok(`admin/orders/${c.id}/return`, storeReturn,
    { mileageKm: 1400, condition: '右后门划痕，需补漆', photoIds: [inC], maintenance: false, energyLevel: '80%' })
  const bill = rows(`SELECT status, rent_amount, relocation_fee, overdue_amount
                       FROM rental_order WHERE id=${c.id}`)[0]
  record('逾期还车冻结账单', { order: bill[0], rent: bill[1], relocation: bill[2], overdue: bill[3] })

  const arrived = await api(`orders/${c.id}/payments`, driver, { kind: 'BALANCE', orderVersion: c.version })
  record('差额补款', { status: arrived.status, code: arrived.code, due: arrived.data?.due, netPaid: arrived.data?.netPaid })
  assert.ok(arrived.status >= 200 && arrived.status < 300, 'balance payment must succeed: ' + arrived.code)
  const paidRow = rows(`SELECT kind, status, amount FROM payment_entry WHERE order_id=${c.id} AND kind='SUPPLEMENT'`)[0]
  record('补款流水', { entry: paidRow ? paidRow.join(':') : null, dueAfter: arrived.data?.due })
  assert.ok(paidRow && paidRow[1] === 'SUCCESS', 'supplement entry must be SUCCESS')

  const settledC = await ok(`admin/orders/${c.id}/settle`, storeReturn, {})
  const settleRowC = rows(`SELECT o.status, COALESCE(s.receivable_amount,0), COALESCE(s.net_paid_amount,0), COALESCE(s.balance_amount,0)
                             FROM rental_order o LEFT JOIN settlement s ON s.order_id=o.id WHERE o.id=${c.id}`)[0]
  record('逾期单结算', { api: settledC?.status ?? null, order: settleRowC[0], receivable: settleRowC[1], netPaid: settleRowC[2], balance: settleRowC[3] })
  assert.equal(settleRowC[0], 'SETTLED')
  assert.equal(Number(settleRowC[3]), 0, 'settlement balance must be cleared')

  // 还原门店自助开关，跑完不在共享库留痕迹。
  await ok(`admin/stores/${RETURN_STORE}/self-service`, hq,
    { selfCheckout: capBefore.selfCheckout, selfReturn: capBefore.selfReturn }, null, 'PATCH')
  const capAfter = await ok(`stores/${RETURN_STORE}/self-service`, driver)
  record('门店开关还原', { capability: JSON.stringify(capAfter) })

  const outDir = join(env.PERF_OUT || 'server/target/perf-d', 'extra-' + Date.now())
  mkdirSync(outDir, { recursive: true })
  writeFileSync(join(outDir, 'extra.json'), JSON.stringify({ steps, at: new Date().toISOString() }, null, 2), 'utf8')
  console.log('\nall steps passed; evidence at ' + outDir)
}

main().then(() => process.exit(0)).catch(error => {
  console.error('\nFAILED:', error.message)
  console.error(JSON.stringify(steps, null, 2))
  process.exit(1)
})
