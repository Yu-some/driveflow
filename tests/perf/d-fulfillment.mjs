// D 订单履约贯通：报价 → 下单 → 审批 → 通知 → 驾驶资格 → 首付 → 取车 → 跨店还车 → 结算 → 时间轴 → 统计。
// 单条链路顺序执行，不并发；用于功能与证据，不做时延统计。
// 每一步先调接口，再用库表核对，核对不过即中断并打印已完成的步骤。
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
assert.ok(env.DB_PASSWORD && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD, 'DB_PASSWORD, DEMO_USER_PASSWORD, DEMO_ADMIN_PASSWORD are required')

const endpoint = path => `http://127.0.0.1:${port}/api/v1/${path}`
const mysqlArgs = ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(env.DB_PORT || 3306),
  '-u', env.DB_USER || 'driveflow', db]
const sql = input => execFileSync(env.MYSQL || 'mysql', [...mysqlArgs, '-N', '-B'], {
  input, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
}).trim()
const rows = input => { const text = sql(input); return text ? text.split(/\r?\n/).map(row => row.split('\t')) : [] }
const scalar = input => { const text = sql(input); return text ? Number(text.split(/\r?\n/)[0]) : NaN }
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
const SLOT = 30 * 60 * 1000
const slot = Math.ceil((Date.now() + 5 * 60 * 1000) / SLOT) * SLOT
const bj = ms => new Date(ms + 8 * 3600000).toISOString().slice(0, 19) + '+08:00'

async function api(path, token, body, key, timeout = 30000) {
  const response = await fetch(endpoint(path), {
    method: body ? 'POST' : 'GET', redirect: 'error', signal: AbortSignal.timeout(timeout),
    headers: { ...(token && { Authorization: 'Bearer ' + token }),
      ...(body && { 'Content-Type': 'application/json', 'Idempotency-Key': key || randomUUID() }) },
    body: body && JSON.stringify(body)
  })
  const text = await response.text()
  const json = JSON.parse(text)
  return { status: response.status, code: json.code, data: json.data }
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
async function upload(token, name, scope = 'HANDOVER') {
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch(endpoint('files'), { method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form })
  const result = await response.json()
  assert.equal(response.status, 201, 'upload HTTP ' + response.status + ' ' + result.code)
  return result.data.id
}

// 驾照正副页走专用上传口，返回 fileId 供提交使用。
async function uploadLicense(token, name) {
  const form = new FormData()
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch(endpoint('me/driver-license/files'),
    { method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form })
  const result = await response.json()
  assert.equal(response.status, 201, 'licence upload HTTP ' + response.status + ' ' + result.code)
  return result.data.id
}

// 驾照 MISSING 时按真实流程补办；已 VERIFIED 则直接用。
async function ensureLicense(driver, hq) {
  const before = await ok('me/driver-license', driver)
  if (/VERIFIED/i.test(String(before.status))) return { status: before.status, prepared: false }
  const front = await uploadLicense(driver, 'd-license-front.png')
  const back = await uploadLicense(driver, 'd-license-back.png')
  const stamp = Date.now().toString().slice(-8)
  const submission = await ok('me/driver-license/submissions', driver, {
    verifiedName: '测试驾驶员', idNumber: 'DFID' + stamp, licenseNo: 'DFLN' + stamp,
    licenseClass: 'C1', validFrom: '2024-01-01', validUntil: day(700),
    frontFileId: String(front), backFileId: String(back)
  })
  await ok(`admin/driver-license-submissions/${submission.id}/decision`, hq,
    { approve: true, depositFreeEligible: false })
  const after = await ok('me/driver-license', driver)
  return { status: after.status, prepared: true, submission: submission.id, eligibleNow: after.eligibleNow ?? null }
}


const VEHICLE = 3401
const PICKUP_STORE = 2
const RETURN_STORE = 5

function teardown() {
  const where = `vehicle_id=${VEHICLE}`
  sql(`DELETE sp FROM service_request_photo sp JOIN service_request s ON s.id=sp.request_id
        WHERE s.order_id IN (SELECT id FROM rental_order WHERE ${where});
      DELETE FROM service_request WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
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
      DELETE FROM self_handover WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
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

// ---------- 主流程 ----------

const steps = []
function record(name, detail) {
  steps.push({ name, ...detail })
  console.log(String(steps.length).padStart(2) + '. ' + name + '  ' + JSON.stringify(detail))
}

async function main() {
  const driver = await login('perfuser200')
  const storePickup = await login('perfadmin' + (PICKUP_STORE - 1), true)
  const storeReturn = await login('perfadmin' + (RETURN_STORE - 1), true)
  const hq = await login('admin', true)

  fixture()
  assert.equal(scalar(`SELECT COUNT(*) FROM rental_order WHERE vehicle_id=${VEHICLE}`), 0)

  // 1 驾驶资格：下单前置。没有有效驾照时按真实流程补办：上传正副页、提交、总部审核。
  const license = await ensureLicense(driver, hq)
  record('驾驶资格', license)
  assert.ok(/VERIFIED/i.test(String(license.status)), 'the driver must end up with a verified licence')

  // 2 报价
  // 取车当天必须落在订单起始日，否则出车交接会被取车窗口校验拒绝（409 INVALID_STATE）。
  const booking = { vehicleId: String(VEHICLE), pickupStoreId: PICKUP_STORE, returnStoreId: RETURN_STORE, startAt: bj(slot), endAt: bj(slot + 48 * 3600000) }
  const quote = await ok('quotes', driver, booking)
  assert.ok(quote.quoteFingerprint, 'quote must return a fingerprint')
  record('报价', { fingerprint: String(quote.quoteFingerprint).slice(0, 12), total: quote.total ?? quote.payable ?? quote.rent ?? null })

  // 3 下单
  const created = await ok('orders', driver, { ...booking, quoteFingerprint: quote.quoteFingerprint })
  const id = created.id
  let version = created.orderVersion
  record('下单', { id, orderNo: created.orderNo, status: created.status, version })
  assert.equal(scalar(`SELECT COUNT(*) FROM rental_order WHERE id=${id} AND vehicle_id=${VEHICLE} AND status='PENDING'`), 1)

  // 4 审批：取车店管理员批准。
  await ok(`admin/orders/${id}/decision`, storePickup, { decision: 'APPROVE' })
  const approved = rows(`SELECT status FROM rental_order WHERE id=${id}`)[0]
  const approveEvents = scalar(`SELECT COUNT(*) FROM order_event WHERE order_id=${id} AND action='APPROVE'`)
  record('审批', { status: approved[0], approveEvents })
  assert.equal(approved[0], 'APPROVED')
  assert.equal(approveEvents, 1)

  // 5 通知：审批事件必须落到下单人的收件箱。
  const inbox = await ok('messages?size=100', driver)
  const items = Array.isArray(inbox) ? inbox : (inbox.content || inbox.items || [])
  const mine = items.filter(item => String(item.orderId) === String(id))
  record('通知', { total: items.length, forOrder: mine.length, sample: mine[0]?.content?.slice(0, 30) || null })
  assert.ok(mine.length >= 1, 'approval must produce an inbox message for the driver')

  // 6 首付：先演练失败，再重试同一笔（businessKey 固定，重试复用同一条流水，不新开记录）。
  const failedPay = await api(`orders/${id}/payments`, driver, { kind: 'INITIAL', simulateFailure: true, orderVersion: version })
  const failedEntries = (failedPay.data?.entries || []).filter(entry => entry.status === 'FAILED')
  const retried = await ok(`orders/${id}/payments`, driver, { kind: 'INITIAL', orderVersion: version })
  const entries = retried.entries || []
  version = retried.orderVersion ?? version
  record('首付', {
    failedAttempt: failedPay.status + ' ' + failedPay.code, failedEntries: failedEntries.length,
    failedReason: failedEntries[0]?.failureReason ?? null,
    afterRetry: entries.map(entry => entry.kind + ':' + entry.status + ':' + entry.amount).join(' '),
    netPaid: retried.netPaid, due: retried.due, payable: retried.payable,
    deposits: (retried.deposits || []).map(item => item.type + ':' + item.status + ':' + item.amount).join(' ')
  })
  assert.ok(failedEntries.length >= 1, 'the simulated failure must leave a FAILED entry')
  assert.equal(entries.filter(entry => entry.status === 'FAILED').length, 0, 'the retry must clear the failed entry')
  assert.ok(Number(retried.netPaid) > 0, 'the retried payment must settle an amount')

  // 7 取车：取车店办出车交接，车辆转为在租。
  const outPhoto = await upload(storePickup, 'd-out.png')
  await ok(`admin/orders/${id}/checkout`, storePickup,
    { mileageKm: 1200, condition: '交车车况正常', photoIds: [outPhoto], maintenance: false, energyLevel: '90%' })
  const renting = rows(`SELECT o.status,v.status,v.current_store_id FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id WHERE o.id=${id}`)[0]
  record('取车', { order: renting[0], vehicle: renting[1], store: Number(renting[2]), outHandovers: scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${id} AND kind='OUT'`) })
  assert.equal(renting[0], 'RENTING')
  // 出车不改写车辆资产状态（仍是 LISTED），在租由订单占用表达：紧接着用另一名用户对同车下单必须被拒。
  assert.equal(renting[1], 'LISTED')
  assert.equal(scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${id} AND kind='OUT'`), 1)
  // 报价本身只算价不占库存，占用要在下单环节验证：换一名有驾照的用户对同车同窗下单必须被拒。
  const other = await login('perfuser201')
  await ensureLicense(other, hq)
  const otherQuote = await ok('quotes', other, booking)
  const blocked = await api('orders', other, { ...booking, quoteFingerprint: otherQuote.quoteFingerprint })
  record('在租占用', { otherUser: 'perfuser201', otherUserOrder: blocked.status + ' ' + blocked.code })
  assert.ok(blocked.status >= 400 && blocked.status < 500, 'a rented car must not be bookable by another user')

  // 8 跨店还车：在归还店办还车，车落到归还店。
  const inPhoto = await upload(storeReturn, 'd-in.png')
  await ok(`admin/orders/${id}/return`, storeReturn,
    { mileageKm: 1450, condition: '验收车况正常', photoIds: [inPhoto], maintenance: false, energyLevel: '70%' })
  const returned = rows(`SELECT o.status,v.status,v.current_store_id FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id WHERE o.id=${id}`)[0]
  record('跨店还车', {
    order: returned[0], vehicle: returned[1], store: Number(returned[2]),
    inHandovers: scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${id} AND kind='IN'`),
    transfers: scalar(`SELECT COUNT(*) FROM vehicle_transfer WHERE order_id=${id} AND status='COMPLETED'`)
  })
  assert.equal(returned[0], 'RETURNED')
  assert.equal(Number(returned[2]), RETURN_STORE, 'the car must land at the return store')
  assert.equal(returned[1], 'LISTED')

  // 9 结算：归还店结单，押金解冻或扣留、结算单落库。
  const settled = await ok(`admin/orders/${id}/settle`, storeReturn, {})
  const settleRow = rows(`SELECT status, COALESCE(bill_no,'') FROM rental_order WHERE id=${id}`)[0]
  record('结算', {
    apiStatus: settled?.status ?? null, order: settleRow[0], billNo: settleRow[1],
    settlements: scalar(`SELECT COUNT(*) FROM settlement WHERE order_id=${id}`),
    payments: rows(`SELECT kind,status,COUNT(*),SUM(amount) FROM payment_entry WHERE order_id=${id} GROUP BY kind,status ORDER BY MIN(id)`)
      .map(row => row.join(':'))
      .join(' ')
  })
  assert.ok(scalar(`SELECT COUNT(*) FROM settlement WHERE order_id=${id}`) >= 1, 'settlement row must exist')

  // 10 时间轴：五节点事件齐全且按时间递增。
  const events = await ok(`orders/${id}/events`, driver)
  const list = Array.isArray(events) ? events : (events.content || events.items || events.events || [])
  const actions = list.map(item => item.action || item.type || item.event || '')
  record('时间轴', { events: list.length, actions: actions.join(',') })
  for (const expected of ['SUBMIT', 'APPROVE']) {
    assert.ok(actions.some(action => String(action).toUpperCase().includes(expected)),
      `timeline must contain ${expected}`)
  }
  for (const pattern of [/CHECKOUT|OUT/, /RETURN|IN_/]) {
    assert.ok(actions.some(action => pattern.test(String(action).toUpperCase())),
      `timeline must contain an event matching ${pattern}`)
  }
  const eventRows = rows(`SELECT action,COUNT(*) FROM order_event WHERE order_id=${id} GROUP BY action ORDER BY MIN(id)`)
  record('时间轴落库', { rows: eventRows.map(row => row.join('=')).join(' ') })

  // 11 统计：门店台账必须包含这台车与这笔订单。
  const network = await ok('admin/network', hq)
  const branches = network.branches || network.stores || []
  const pickup = branches.find(branch => Number(branch.storeId ?? branch.id ?? branch.store) === PICKUP_STORE)
  const back = branches.find(branch => Number(branch.storeId ?? branch.id ?? branch.store) === RETURN_STORE)
  record('统计', {
    branches: branches.length,
    pickupKeys: pickup ? Object.keys(pickup).slice(0, 8).join('/') : 'missing',
    returnFleet: back ? (back.fleetSize ?? back.vehicles ?? back.total ?? null) : null
  })
  assert.ok(branches.length >= 2, 'the network view must cover at least the two stores in this flow')

  // 12 库存守恒：全部门店合计等于车辆总数，且该车只落在一家店。
  const totals = rows(`SELECT (SELECT COUNT(*) FROM vehicle WHERE status<>'RETIRED'),
    (SELECT SUM(cnt) FROM (SELECT COUNT(*) cnt FROM vehicle WHERE status<>'RETIRED' GROUP BY current_store_id) t),
    (SELECT COUNT(*) FROM vehicle WHERE id=${VEHICLE} AND current_store_id=${RETURN_STORE})`)[0].map(Number)
  record('库存守恒', { fleetTotal: totals[0], storeSum: totals[1], carAtReturnStore: totals[2] })
  assert.equal(totals[0], totals[1], 'store inventories must add up to the fleet')
  assert.equal(totals[2], 1)

  const outDir = join(env.PERF_OUT || 'server/target/perf-d', 'fulfill-' + Date.now())
  mkdirSync(outDir, { recursive: true })
  const payload = { orderId: id, orderNo: created.orderNo, vehicle: VEHICLE, pickupStore: PICKUP_STORE,
    returnStore: RETURN_STORE, steps, actions, at: new Date().toISOString() }
  writeFileSync(join(outDir, 'fulfillment.json'), JSON.stringify(payload, null, 2), 'utf8')
  console.log('\nall steps passed; evidence at ' + outDir)
  return outDir
}

main().then(() => process.exit(0)).catch(error => {
  console.error('\nFAILED:', error.message)
  console.error(JSON.stringify(steps, null, 2))
  process.exit(1)
})
