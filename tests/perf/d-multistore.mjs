// D 模块多门店专项压测：NFR29 还车余位、NFR37 门店经营统计、NFR34 跨店验收入库、NFR36 库存一致性。
// 口径按 docs/05-系统测试报告/测试计划与用例.md：正常时延场景预热 30 秒、采样 120 秒、重复 3 轮，
// 每轮技术错误率低于 1%；正常与维保、本店与总部分别计时，不合并百分位。
// 业务前置状态的恢复全部在计时区间外完成：恢复写在 request() 里，计时点在 request() 返回之后。
// 只连本机 127.0.0.1 的隔离库（DB_NAME 不能是业务库 driveflow），不产出凭据与日志。
import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { environment, rounds, save, seconds, smoke, summarize, warm } from './measure.mjs'

const env = process.env
const port = Number(env.PERF_PORT || 18249)
const db = env.DB_NAME || 'driveflow_test'
assert.ok(db !== 'driveflow', 'Use the isolated database, not the application database')
assert.ok(env.DB_PASSWORD && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD)
const endpoint = path => `http://127.0.0.1:${port}/api/v1/${path}`
const mysqlArgs = ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(env.DB_PORT || 3306),
  '-u', env.DB_USER || 'driveflow', db]

function sql(input) {
  return execFileSync(env.MYSQL || 'mysql', [...mysqlArgs, '-N', '-B'], {
    input, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
  }).trim()
}
const rows = input => { const text = sql(input); return text ? text.split(/\r?\n/).map(row => row.split('\t')) : [] }
const scalar = input => { const text = sql(input); return text ? Number(text.split(/\r?\n/)[0]) : NaN }
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)
const SLOT = 30 * 60 * 1000
// 分时订单一律按"当前时刻向上取整到半小时"现算：整套压测跑四十多分钟，固定常量会过期。
const slotNow = () => Math.ceil((Date.now() + 5 * 60 * 1000) / SLOT) * SLOT
const bj = ms => new Date(ms + 8 * 3600000).toISOString().slice(0, 19) + '+08:00'
const enc = ms => encodeURIComponent(bj(ms))

// 恢复语句走独立的 mysql 进程（spawn + stdin，异步，不阻塞事件循环）。
// 曾用常驻 mysql 交互管道发哨兵，但批处理模式下输出到管道是块缓冲，哨兵迟迟不 flush 会把请求挂死。
const pipeLimit = 8
let pipeBusy = 0
const pipeQueue = []
function pipe(text) {
  const start = () => {
    pipeBusy++
    return new Promise((resolve, reject) => {
      const proc = spawn(env.MYSQL || 'mysql', [...mysqlArgs, '-N', '-B'],
        { env: { ...env, MYSQL_PWD: env.DB_PASSWORD } })
      let errors = ''
      proc.stderr.setEncoding('utf8')
      proc.stderr.on('data', chunk => { errors += chunk })
      proc.on('error', reject)
      proc.on('close', code => {
        if (code === 0) return resolve()
        reject(Object.assign(new Error(errors.trim().split(/\r?\n/)[0] || 'mysql exit ' + code), { technical: true }))
      })
      proc.stdin.end(text)
    }).finally(() => { pipeBusy--; pipeQueue.shift()?.() })
  }
  if (pipeBusy >= pipeLimit) return new Promise(resolve => pipeQueue.push(resolve)).then(start)
  return start()
}

async function api(path, token, body, key, timeout = 20000) {
  const response = await fetch(endpoint(path), {
    method: body ? 'POST' : 'GET', redirect: 'error', signal: AbortSignal.timeout(timeout),
    headers: {
      ...(token && { Authorization: 'Bearer ' + token }),
      ...(body && { 'Content-Type': 'application/json', 'Idempotency-Key': key || randomUUID() })
    }, body: body && JSON.stringify(body)
  })
  const text = await response.text()
  if (response.status >= 500) throw Object.assign(new Error('HTTP ' + response.status), { technical: true })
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
async function upload(token, name) {
  const form = new FormData()
  form.append('scope', 'HANDOVER')
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch(endpoint('files'), { method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form })
  const result = await response.json()
  assert.equal(response.status, 201, 'upload HTTP ' + response.status + ' ' + result.code)
  return result.data.id
}

// 压测驱动：与 measure.mjs 的 measure 同构，按规范给场景阈值，预热期失败只记录不中断。
async function run(name, clients, labels, request, limits) {
  const samples = [], warmFailures = []
  const start = performance.now(), end = start + (warm + seconds) * 1000
  await Promise.all(Array.from({ length: clients }, async (_, i) => {
    let turn = 0
    while (performance.now() < end) {
      const label = labels[turn % labels.length]
      const op = await request(i, turn++, label)
      const t = performance.now()
      if (t >= end) break
      const row = { label, i, at: Math.round(t - start) }
      try {
        const data = await op.send()
        row.ms = performance.now() - t
        op.check(data)
      } catch (error) {
        row.ms ??= performance.now() - t
        row.technical = /^HTTP 5/.test(error.message) ||
          ['TypeError', 'TimeoutError', 'AbortError', 'SyntaxError'].includes(error.name)
        row.error = /^HTTP \d+/.test(error.message) ? String(error.message).slice(0, 80) : String(error.message).slice(0, 80)
      }
      if (t - start >= warm * 1000) samples.push(row)
      else if (row.error) warmFailures.push(row)
    }
  }))
  const report = labels.map(label => summarize(label, samples.filter(s => s.label === label), seconds, limits[label]))
  save(name, { report, samples, warmFailures, clients, warm, seconds })
  console.table(report)
  if (warmFailures.length) console.log(name, 'warmup failures', warmFailures.length, warmFailures.slice(0, 3))
  return { report, samples, warmFailures }
}

// ---------- 夹具与清理 ----------

const snapshot = () => sql(`SELECT (SELECT COUNT(*) FROM store),
  (SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id WHERE o.order_no LIKE 'HIST%'),
  (SELECT COUNT(*) FROM vehicle),(SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'MSA%' AND status='RENTING')`)

const REFERENCE_TABLES = ['after_rental_case', 'invoice_request', 'loyalty_point_entry', 'order_change',
  'order_pickup_guide', 'order_reminder', 'order_review', 'payment_entry', 'self_handover', 'settlement',
  'user_coupon', 'return_appointment', 'vehicle_transfer', 'order_event']

// 删除指定订单及其从表记录，顺序按外键依赖从子到父。
function dropOrders(where) {
  const pick = table => `DELETE FROM ${table} WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});`
  sql(`DELETE sp FROM service_request_photo sp JOIN service_request s ON s.id=sp.request_id
      WHERE s.order_id IN (SELECT id FROM rental_order WHERE ${where});
    DELETE FROM service_request WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
    DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
      WHERE h.order_id IN (SELECT id FROM rental_order WHERE ${where});
    DELETE FROM handover WHERE order_id IN (SELECT id FROM rental_order WHERE ${where});
    DELETE FROM notification WHERE event_id IN (SELECT id FROM order_event
      WHERE order_id IN (SELECT id FROM rental_order WHERE ${where}));
    ${REFERENCE_TABLES.map(pick).join('\n    ')}
    DELETE FROM rental_order WHERE ${where}`)
}

function seed() {
  const seeded = snapshot()
  if (seeded !== '100\t100000\t1000\t202') {
    assert.equal(scalar('SELECT COUNT(*) FROM store'), 100, 'Run the P07 seed first (multistore.sql)')
    assert.equal(scalar(`SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id
      WHERE o.order_no LIKE 'HIST%'`), 100000, 'The 100,000 historical return appointments are missing')
  }
  sql(readFileSync(new URL('./d-return.sql', import.meta.url), 'utf8'))
  assert.equal(scalar("SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'DMSA%' AND status='RENTING'"), 200)
  assert.equal(scalar('SELECT COUNT(*) FROM vehicle WHERE id BETWEEN 3001 AND 3200'), 200)
  assert.equal(scalar(`SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id
    WHERE o.order_no LIKE 'DMSA%' AND a.status='APPROVED'`), 200)
  assert.equal(scalar(`SELECT MAX(c) FROM (SELECT a.store_id,a.appointment_date,a.start_hour,COUNT(*) c
    FROM return_appointment a JOIN rental_order o ON o.id=a.order_id WHERE o.order_no LIKE 'DMSA%' GROUP BY 1,2,3) x`), 3)
  console.log('fixture', sql(`SELECT (SELECT COUNT(*) FROM store),(SELECT COUNT(*) FROM return_appointment),
    (SELECT COUNT(*) FROM vehicle),(SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'DMSA%')`))
}

function teardown() {
  // NFR36 会临时造 3301 并挂自己格式的订单，因此除了 DMS 夹具单，3001-3400 车上的订单也要一起清。
  dropOrders("order_no LIKE 'DMS%' OR vehicle_id BETWEEN 3001 AND 3400")
  sql(`DELETE FROM vehicle_transfer WHERE vehicle_id BETWEEN 3001 AND 3400;
    DELETE FROM vehicle_status_history WHERE vehicle_id BETWEEN 3001 AND 3400;
    DELETE FROM vehicle WHERE id BETWEEN 3001 AND 3400`)
  assert.equal(snapshot(), '100\t100000\t1000\t202', 'the P07 snapshot must be restored after the D run')
  console.log('teardown restored the P07 snapshot')
}

// 归还前恢复：把该单与车辆退回"在租、车在取车店、预约已通过、无 IN 凭证与流转"的前置状态。
function restoreOrder(order) {
  return pipe(`UPDATE rental_order SET status='RENTING',overdue_amount=0,bill_no=NULL,
      final_bill_snapshot=NULL,bill_frozen_at=NULL WHERE id=${order.id};
    DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id WHERE h.order_id=${order.id} AND h.kind='IN';
    DELETE FROM handover WHERE order_id=${order.id} AND kind='IN';
    DELETE FROM vehicle_transfer WHERE order_id=${order.id};
    DELETE FROM vehicle_status_history WHERE vehicle_id=${order.vehicle} AND status='MAINTENANCE';
    UPDATE vehicle_status_history SET valid_to=NULL WHERE vehicle_id=${order.vehicle} AND status='LISTED';
    UPDATE return_appointment SET status='APPROVED' WHERE order_id=${order.id} AND status='COMPLETED';
    UPDATE vehicle SET current_store_id=${order.pickup},status='LISTED' WHERE id=${order.vehicle};
    DELETE FROM order_event WHERE order_id=${order.id} AND action IN ('RETURN','RETURN_EXPIRE')`)
}

function dOrders(limit = 200) {
  return rows(`SELECT o.id,o.order_no,o.vehicle_id,o.pickup_store_id,o.return_store_id,o.user_id
    FROM rental_order o WHERE o.order_no LIKE 'DMSA%' ORDER BY o.order_no LIMIT ${limit}`)
    .map(([id, no, vehicle, pickup, store, user]) => ({
      id: Number(id), no, vehicle: Number(vehicle), pickup: Number(pickup), store: Number(store),
      user: Number(user), token: null
    }))
}

const returnBody = (mileage, maintenance, photo) => ({
  mileageKm: mileage, condition: maintenance ? '异常车，转维保复检' : '验收车况正常',
  photoIds: [photo], maintenance, energyLevel: '80%'
})

// 每轮结果都落盘；任一轮不达标只记账，跑满 3 轮后统一判定，避免第一轮中断丢掉后续证据。
const failures = []
function judge(name, report) {
  if (smoke) return true
  const bad = report.filter(item => !item.pass)
  if (bad.length) failures.push({ name, bad })
  return bad.length === 0
}

// ---------- NFR29 还车余位 ----------

async function nfr29() {
  const orders = dOrders(100)
  assert.equal(orders.length, 100)
  const tokens = new Map()
  for (const order of orders) {
    const name = 'perfuser' + (order.user - 10001)
    if (!tokens.has(name)) tokens.set(name, await login(name))
    order.token = tokens.get(name)
  }
  let maxSlots = 0
  for (let round = 1; round <= rounds; round++) {
    const { report } = await run(`nfr29-slots-${round}`, 100, ['slots'], async (i, turn) => {
      const order = orders[i]
      const store = 1 + (turn % 100)
      const date = day(2 + (turn % 3))
      return {
        send: async () => {
          const result = await api(`orders/${order.id}/return-slots?storeId=${store}&date=${date}`, order.token)
          assert.ok(result.status === 200 && result.code === 'OK', `HTTP ${result.status} ${result.code}`)
          return result.data
        },
        check: data => {
          assert.ok(Array.isArray(data.slots) && data.slots.length > 0, 'slots must not be empty')
          assert.ok(data.slots.every(slot => slot.remaining >= 0), 'remaining must never go negative')
          assert.ok(data.slots.every(slot => Number.isInteger(slot.hour) && slot.hour >= 0 && slot.hour < 24), 'hour out of range')
          assert.match(String(data.fee), /^\d+(\.\d+)?$/, 'fee must be numeric')
          maxSlots = Math.max(maxSlots, data.slots.length)
        }
      }
    }, { slots: 300 })
    judge(`nfr29-${round}`, report)
  }
  await samples()
  console.log('NFR29 max slots per response', maxSlots)
}

// 容量 3 的 71 号店：待审 1 + 已通过 1 → 第三人见 1 个余位；本人改约排除本人占位；其他日期单独计算。
async function samples() {
  const store = 71, date = day(4)
  const orders = rows(`SELECT o.id,o.order_no,o.user_id FROM rental_order o WHERE o.order_no LIKE 'DMSQ%' ORDER BY o.order_no`)
    .map(([id, no, user]) => ({ id: Number(id), no, user: Number(user) }))
  assert.equal(orders.length, 4)
  for (const order of orders) order.token = await login('perfuser' + (order.user - 10001))
  const admin = await login('admin', true)
  const capacity = scalar(`SELECT capacity FROM store_time_slot WHERE store_id=${store} AND start_hour=10`)
  assert.equal(capacity, 3)
  const remaining = async (order, on = date, hour = 10) => {
    const data = await ok(`orders/${order.id}/return-slots?storeId=${store}&date=${on}`, order.token)
    return data.slots.find(slot => slot.hour === hour)?.remaining
  }
  // 样例可重复：先撤掉该店该日的活跃预约。
  sql(`UPDATE return_appointment SET status='CANCELLED' WHERE store_id=${store} AND appointment_date='${date}' AND start_hour=10`)
  const before = { stranger: await remaining(orders[2]), self: await remaining(orders[0]), otherDay: await remaining(orders[3], day(5)) }
  assert.deepEqual(before, { stranger: 3, self: 3, otherDay: 3 })

  const body = (hour = 10, on = date, previousId = null) => ({ storeId: store, date: on, hour, fee: 0, abnormal: false, previousId })
  // 每次提交都要带上该单当前的活跃预约编号，否则服务端按 INVALID_STATE 拒绝。
  const submit = async (order, hour = 10, on = date) => {
    const detail = await ok(`orders/${order.id}`, order.token)
    return ok(`orders/${order.id}/return-appointments`, order.token, body(hour, on, detail.appointment?.id ?? null))
  }
  await submit(orders[0])
  const pending = await submit(orders[1])
  await ok(`admin/orders/${orders[1].id}/return-appointments/${pending.appointment.id}/decision`, admin, { decision: 'APPROVE' })
  const afterTwo = { stranger: await remaining(orders[2]), self: await remaining(orders[0]) }
  assert.deepEqual(afterTwo, { stranger: 1, self: 2 }, 'a pending and an approved appointment must leave one seat; own seat is excluded')

  await submit(orders[2])
  const full = { stranger: await remaining(orders[3]), self: await remaining(orders[0]), otherDay: await remaining(orders[3], day(5)) }
  assert.deepEqual(full, { stranger: 0, self: 1, otherDay: 3 }, 'a full hour shows zero for others; other dates stay independent')
  const denied = await api(`orders/${orders[3].id}/return-appointments`, orders[3].token, body())
  assert.deepEqual([denied.status, denied.code], [409, 'SLOT_FULL'])

  // 本人改约到相邻小时，原占位随之释放，新时段同样排除本人。
  await submit(orders[0], 11)
  const moved = { eleven: await remaining(orders[0], date, 11), elevenStranger: await remaining(orders[3], date, 11), ten: await remaining(orders[0]) }
  assert.deepEqual(moved, { eleven: 3, elevenStranger: 2, ten: 1 })
  save('nfr29-samples', { capacity, before, afterTwo, full, denied: denied.code, moved })
  console.log('NFR29 samples', { capacity, before, afterTwo, full, moved })
}

// ---------- NFR37 门店经营统计 ----------

async function nfr37() {
  let hq = await login('admin', true)
  let branches = []
  for (let i = 0; i < 10; i++) branches.push({ store: i + 1, token: await login('perfadmin' + i, true) })
  for (let round = 1; round <= rounds; round++) {
    // 令牌有有效期，三轮连续压测会跨过它，每轮开始重新登录，避免把 401 记成接口失败。
    if (round > 1) {
      logins.clear()
      hq = await login('admin', true)
      branches = []
      for (let i = 0; i < 10; i++) branches.push({ store: i + 1, token: await login('perfadmin' + i, true) })
    }
    const branchRun = await run(`nfr37-branch-${round}`, 50, ['branch'], async i => {
      const user = branches[i % 10]
      return {
        send: async () => {
          const result = await api('admin/network', user.token)
          assert.ok(result.status === 200 && result.code === 'OK', `HTTP ${result.status} ${result.code}`)
          return result.data
        },
        check: data => {
          assert.equal(data.branches.length, 1, 'a branch account must only see its own store')
          assert.equal(Number(data.branches[0].id), user.store)
          assert.ok(Array.isArray(data.flows) && data.flows.every(flow => Number(flow.fromId) === user.store || Number(flow.toId) === user.store),
            'a branch account must not see unrelated flows')
        }
      }
    }, { branch: 2000 })
    judge(`nfr37-branch-${round}`, branchRun.report)

    let last
    const hqRun = await run(`nfr37-hq-${round}`, 50, ['network'], async () => ({
      send: async () => {
        const result = await api('admin/network', hq)
        assert.ok(result.status === 200 && result.code === 'OK', `HTTP ${result.status} ${result.code}`)
        return result.data
      },
      check: data => {
        assert.equal(data.branches.length, 100, 'headquarters must see all 100 stores')
        assert.equal(new Set(data.branches.map(row => Number(row.id))).size, 100)
        last = data
      }
    }), { network: 2000 })
    judge(`nfr37-hq-${round}`, hqRun.report)
    if (round === 1) {
      try {
        await ledger(last)
      } catch (error) {
        failures.push({ name: 'nfr37-ledger', bad: [{ error: String(error.message) }] })
      }
    }
  }
}

// 对照收款、交接与流转台账逐店核对，并核对重复改约不重复累计收入。
async function ledger(network) {
  const actual = new Map(network.branches.map(row => [Number(row.id), row]))
  const expected = rows(`SELECT s.id,
      (SELECT COUNT(*) FROM vehicle v WHERE v.current_store_id=s.id AND v.status='LISTED') AS fleet,
      (SELECT COUNT(*) FROM handover h WHERE h.kind='IN' AND h.store_id=s.id) AS returned,
      (SELECT COUNT(*) FROM vehicle_transfer t WHERE t.order_id IS NOT NULL AND t.to_store_id=s.id) AS crossReturns,
      (SELECT COALESCE(SUM(p.paid_amount),0) FROM settlement p JOIN rental_order o ON o.id=p.order_id
        WHERE o.return_store_id=s.id) AS revenue,
      (SELECT COUNT(*) FROM rental_order o WHERE o.status='APPROVED' AND o.start_date=CURDATE() AND o.pickup_store_id=s.id) AS pickups,
      (SELECT COUNT(*) FROM rental_order o WHERE o.status='RENTING' AND o.end_date=CURDATE() AND o.return_store_id=s.id) AS due
    FROM store s ORDER BY s.id`)
  const mismatch = []
  for (const [id, fleet, returned, crossReturns, revenue, pickups, due] of expected) {
    const row = actual.get(Number(id))
    assert.ok(row, 'store ' + id + ' missing from the network report')
    const want = { fleet, returned, crossReturns, pickups, due }
    for (const [key, value] of Object.entries(want))
      if (Number(row[key]) !== Number(value)) mismatch.push({ store: Number(id), key, got: row[key], want: Number(value) })
    if (Number(Number(row.revenue).toFixed(2)) !== Number(Number(revenue).toFixed(2)))
      mismatch.push({ store: Number(id), key: 'revenue', got: row.revenue, want: Number(revenue) })
  }
  // 改约实验只用不参与跨店验收的样例订单，收入口径取自收款台账。
  const order = rows(`SELECT o.id,o.order_no,o.return_store_id,o.user_id FROM rental_order o
    WHERE o.order_no LIKE 'DMSQ%' ORDER BY o.order_no LIMIT 1`)[0]
  const target = Number(order[2])
  const paid = `SELECT COALESCE(SUM(p.paid_amount),0) FROM settlement p JOIN rental_order o ON o.id=p.order_id
    WHERE o.return_store_id=${target}`
  const before = Number(rows(paid)[0][0])
  const token = await login('perfuser' + (Number(order[3]) - 10001))
  for (const hour of [10, 11, 12]) {
    // 改约必须带上该单当前的活跃预约 id，否则网关按 INVALID_STATE 拒绝。
    const active = rows(`SELECT id FROM return_appointment WHERE order_id=${Number(order[0])}
      AND active_order IS NOT NULL ORDER BY id DESC LIMIT 1`)[0]
    await ok(`orders/${Number(order[0])}/return-appointments`, token,
      { storeId: target, date: day(2), hour, fee: 0, abnormal: false, previousId: active ? Number(active[0]) : null })
  }
  const after = Number(rows(paid)[0][0])
  assert.equal(after, before, 'rescheduling must not count revenue twice')
  save('nfr37-ledger', { mismatch, stores: expected.length, revenueStore: target, revenueBefore: before, revenueAfter: after })
  assert.deepEqual(mismatch, [], 'the network report must match the settlement, handover and transfer ledger')
  console.log('NFR37 ledger matched', expected.length, 'stores; revenue unchanged after three reschedules')
}

// ---------- NFR34 跨店验收入库 ----------

async function nfr34(branch) {
  const orders = dOrders(200)
  const maintenance = branch === 'maintenance'
  const admins = []
  for (let i = 0; i < 10; i++) {
    const token = await login('perfadmin' + i, true)
    admins.push({ token, store: i + 1, photo: await upload(token, `d-return-${branch}-${i}.png`) })
  }
  const sessions = Array.from({ length: 50 }, (_, i) => ({
    admin: admins[i % 10],
    orders: orders.filter((_, index) => index % 50 === i)
  }))
  sessions.forEach((session, i) => {
    assert.equal(session.orders.length, 4)
    for (const order of session.orders) assert.equal(order.store, admins[i % 10].store, 'fixture store and account must line up')
  })
  let served = 0
  const touched = new Set()
  for (let round = 1; round <= rounds; round++) {
    await Promise.all(orders.map(restoreOrder))
    const result = await run(`nfr34-${branch}-${round}`, 50, ['return'], async (i, turn) => {
      const session = sessions[i]
      const target = session.orders[turn % session.orders.length]
      await restoreOrder(target)
      touched.add(target.id)
      return {
        send: async () => {
          const response = await api(`admin/orders/${target.id}/return`, session.admin.token,
            returnBody(300 + turn, maintenance, session.admin.photo))
          assert.ok(response.status === 200 && response.code === 'OK', `HTTP ${response.status} ${response.code}`)
          return response.data
        },
        check: data => {
          assert.equal(data.status, 'RETURNED')
          assert.equal(Number(data.id), target.id)
          served++
        }
      }
    }, { return: 1500 })
    judge(`nfr34-${branch}-${round}`, result.report)
    assert.ok(result.report[0].errorPct < 1, 'technical error rate must stay under 1%')
    const bad = await verifyReturn(maintenance, touched)
    if (bad) failures.push({ name: `nfr34-${branch}-${round}-data`, bad })
    console.log(`NFR34 ${branch} round ${round}: ${result.samples.length} samples, data mismatches ${bad}`)
  }
  console.log('NFR34 ' + branch + ' accepted requests', served, 'distinct orders', touched.size)
}

// 核对口径：凡已归还的夹具单，必须恰有一条归还店 IN 凭证、一条跨店流转、账单已冻结、预约已 COMPLETED；
// 车辆必须停在归还店且状态符合分支（正常 LISTED / 维保 MAINTENANCE）。
// 一轮里同一单会被反复恢复再归还，采样结束时并非 200 单全部停在 RETURNED，
// 因此核对针对"已完成归还"的订单逐单校验（不一致数必须为 0），并单独记录本轮触达的订单数。
async function verifyReturn(maintenance, touched) {
  const status = maintenance ? "'MAINTENANCE'" : "'LISTED'"
  const returned = scalar("SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'DMSA%' AND status='RETURNED'")
  const bad = scalar(`SELECT COUNT(*) FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id
    WHERE o.order_no LIKE 'DMSA%' AND o.status='RETURNED' AND (v.current_store_id<>o.return_store_id
      OR v.status<>${status}
      OR (SELECT COUNT(*) FROM handover h WHERE h.order_id=o.id AND h.kind='IN' AND h.store_id=o.return_store_id)<>1
      OR (SELECT COUNT(*) FROM vehicle_transfer t WHERE t.order_id=o.id AND t.status='COMPLETED'
            AND t.from_store_id=o.pickup_store_id AND t.to_store_id=o.return_store_id)<>1
      OR o.bill_no IS NULL OR o.final_bill_snapshot IS NULL OR o.bill_frozen_at IS NULL
      OR (SELECT COUNT(*) FROM return_appointment a WHERE a.order_id=o.id AND a.status='COMPLETED')<>1)`)
  save(`nfr34-${maintenance ? 'maintenance' : 'normal'}-verify`,
    { returned, mismatched: bad, touched: touched ? touched.size : null })
  assert.ok(returned > 0, 'the round must return at least one fixture order')
  return bad
}

// ---------- NFR36 库存一致性 ----------

async function rentable(store, token) {
  const win = slotNow()
  const data = await ok(`vehicles?pickupStoreId=${store}&returnStoreId=${store}&startAt=${enc(win)}&endAt=${enc(win + 24 * 3600000)}`, token)
  return new Set(data.items.map(car => Number(car.id)))
}

function inventory() {
  return sql(`SELECT COUNT(*),SUM(current_store_id IS NULL),SUM(status='LISTED'),SUM(status='MAINTENANCE') FROM vehicle`)
}

async function nfr36() {
  const hq = await login('admin', true)
  const storeOne = await login('perfadmin0', true)
  const storeTwo = await login('perfadmin1', true)
  const storeFive = await login('perfadmin4', true)
  const driver = await login('perfuser200')
  const [retry, swap, arrival] = [dOrders(1)[0], null, dOrders(2)[1]]
  assert.equal(retry.store, 1)
  assert.equal(arrival.store, 2)
  assert.equal(arrival.pickup, 12)

  // 上一轮若中断，3301 上可能还挂着订单与调拨单，先按外键顺序清掉再重建。
  sql(`DELETE FROM vehicle_transfer WHERE vehicle_id=3301`)
  dropOrders('vehicle_id=3301')
  sql(`DELETE FROM vehicle_status_history WHERE vehicle_id=3301;
    DELETE FROM vehicle WHERE id=3301`)
  sql(`INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
    VALUES (3301,'DMSW-001','Perf','ModelW','SUV',5,300,'LISTED',5,5)`)
  sql(`INSERT INTO vehicle_status_history(vehicle_id,status,valid_from)
    VALUES (3301,'LISTED',DATE_SUB(NOW(3),INTERVAL 30 DAY))`)

  const resetSwap = () => {
    dropOrders('vehicle_id=3301')
    sql(`DELETE FROM vehicle_transfer WHERE vehicle_id=3301;
      UPDATE vehicle_status_history SET valid_to=NULL WHERE vehicle_id=3301 AND status='LISTED';
      UPDATE vehicle SET current_store_id=5,status='LISTED' WHERE id=3301`)
  }

  // 先跑一次归还并取得目标店下单可用的报价指纹，供后续并发轮次使用。
  await restoreOrder(arrival)
  await ok(`admin/orders/${arrival.id}/return`, storeTwo, returnBody(310, false, await upload(storeTwo, 'd-arrival.png')))
  const arrivalWin = slotNow()
  const arrivalInput = { vehicleId: String(arrival.vehicle), pickupStoreId: 2, returnStoreId: 2, startAt: bj(arrivalWin), endAt: bj(arrivalWin + 48 * 3600000) }
  const fingerprint = (await ok('quotes', driver, arrivalInput)).quoteFingerprint
  assert.ok(fingerprint, 'the arrival quote must produce a fingerprint')
  await restoreOrder(arrival)

  const results = []
  for (let round = 1; round <= rounds; round++) {
    // 组 1：同车归还重试，两个会话同步起跑。
    await restoreOrder(retry)
    const [first, second] = await Promise.all([
      api(`admin/orders/${retry.id}/return`, storeOne, returnBody(320 + round, false, await upload(storeOne, `d-retry-${round}.png`))),
      api(`admin/orders/${retry.id}/return`, hq, returnBody(340 + round, false, await upload(hq, `d-retry-hq-${round}.png`)))
    ])
    const codes = [first, second].map(item => item.status + ' ' + item.code).sort()
    const inHandovers = scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${retry.id} AND kind='IN'`)
    const transfers = scalar(`SELECT COUNT(*) FROM vehicle_transfer WHERE order_id=${retry.id}`)
    const state = rows(`SELECT o.status,v.current_store_id,v.status FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id WHERE o.id=${retry.id}`)[0]
    results.push({ group: 'retry', round, codes, inHandovers, transfers, state })
    assert.equal(codes.filter(code => code === '200 OK').length, 1, 'exactly one of the two concurrent returns may win')
    assert.match(codes.join('|'), /^200 OK\|409 (INVALID_STATE|ORDER_VERSION_CHANGED)$/, 'the other session must be rejected')
    assert.deepEqual([inHandovers, transfers], [1, 1], 'a retried return must not duplicate the IN handover or the transfer')
    assert.deepEqual(state, ['RETURNED', '1', 'LISTED'])

    // 组 2：调度确认与新租车订单竞争（车 3301 在店 5，申请调往店 6）。
    resetSwap()
    await ok('admin/transfers', storeFive, { vehicleId: 3301, toStoreId: 6 })
    const transferId = scalar('SELECT id FROM vehicle_transfer WHERE vehicle_id=3301 AND status=\'PENDING\'')
    const swapWin = slotNow()
    const booking = { vehicleId: '3301', pickupStoreId: 5, returnStoreId: 5, startAt: bj(swapWin), endAt: bj(swapWin + 48 * 3600000) }
    const quote = await ok('quotes', driver, booking)
    const created = await ok('orders', driver, { ...booking, quoteFingerprint: quote.quoteFingerprint })
    const [move, decide] = await Promise.all([
      api(`admin/transfers/${transferId}/decision`, hq, { approve: true }),
      api(`admin/orders/${created.id}/decision`, storeFive, { decision: 'APPROVE' })
    ])
    const after = rows(`SELECT (SELECT status FROM rental_order WHERE id=${created.id}),
      (SELECT status FROM vehicle_transfer WHERE id=${transferId}),
      (SELECT current_store_id FROM vehicle WHERE id=3301)`)[0]
    const [orderStatus, transferStatus, carStore] = after
    results.push({ group: 'swap', round, move: move.status + ' ' + move.code, decide: decide.status + ' ' + decide.code, orderStatus, transferStatus, carStore: Number(carStore) })
    // 车已接单就不得再被调走；车已调走就不得再接取车店为店 5 的单。
    // 调拨确认撞上活跃订单时接口返回 409 TRANSFER_CONFLICT，且不改调拨单状态（仍是 PENDING，不是 REJECTED）。
    const moveOk = move.status === 200
    assert.ok(!(moveOk && decide.status === 200), 'the transfer and the pickup approval must not both succeed')
    if (moveOk) {
      assert.equal(transferStatus, 'COMPLETED')
      assert.equal(Number(carStore), 6)
      assert.notEqual(orderStatus, 'APPROVED', 'a relocated car must not keep an approved pickup at the source store')
    } else {
      assert.match(move.status + ' ' + move.code, /^409 (TRANSFER_CONFLICT|INVALID_STATE)$/, 'the blocked decision must report a conflict')
      assert.equal(transferStatus, 'PENDING', 'a refused decision must leave the pending transfer untouched')
      assert.equal(Number(carStore), 5)
    }
    const both = [await rentable(5, driver), await rentable(6, driver)]
    assert.ok(!(both[0].has(3301) && both[1].has(3301)), 'the same car must never be rentable at two stores at once')

    // 组 3：归还与目标店新订单竞争（DMSA0002：车 3002，取车店 12，归还店 2）。
    await restoreOrder(arrival)
    const [returned, ordered] = await Promise.all([
      api(`admin/orders/${arrival.id}/return`, storeTwo, returnBody(360 + round, false, await upload(storeTwo, `d-arrival-${round}.png`))),
      api('orders', driver, { ...arrivalInput, quoteFingerprint: fingerprint })
    ])
    const settled = rows(`SELECT o.status,v.current_store_id,v.status FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id WHERE o.id=${arrival.id}`)[0]
    const newOrder = ordered.status === 200 ? ordered.data : null
    results.push({
      group: 'arrival', round, returned: returned.status + ' ' + returned.code,
      ordered: ordered.status + ' ' + ordered.code, order: settled, booked: newOrder && newOrder.status
    })
    if (newOrder) {
      assert.equal(settled[0], 'RETURNED', 'a new order at the target store requires the arrival to have committed')
      assert.equal(Number(settled[1]), 2, 'a new order at the target store requires the car to be there')
      assert.equal(settled[2], 'LISTED')
    }
    if (newOrder) sql(`DELETE FROM order_event WHERE order_id=${newOrder.id}`)
  }

  // 失败回滚：归还事务先写 IN 交接再校验照片，照片校验失败时整笔必须回滚（不留交接、不动车辆与订单）。
  await restoreOrder(retry)
  const snapshotOf = order => rows(`SELECT
    (SELECT status FROM rental_order WHERE id=${order.id}),
    (SELECT COUNT(*) FROM handover WHERE order_id=${order.id} AND kind='IN'),
    (SELECT COUNT(*) FROM vehicle_transfer WHERE order_id=${order.id}),
    (SELECT COUNT(*) FROM order_event WHERE order_id=${order.id} AND action IN ('RETURN','RETURN_EXPIRE')),
    (SELECT current_store_id FROM vehicle WHERE id=${order.vehicle}),
    (SELECT status FROM vehicle WHERE id=${order.vehicle}),
    (SELECT COUNT(*) FROM return_appointment WHERE order_id=${order.id} AND status='APPROVED'),
    (SELECT COALESCE(bill_no,'') FROM rental_order WHERE id=${order.id})`)[0]
  const beforeFail = snapshotOf(retry)
  const badPhoto = await api(`admin/orders/${retry.id}/return`, storeOne, returnBody(500, false, randomUUID()))
  const afterFail = snapshotOf(retry)
  results.push({ group: 'rollback', code: badPhoto.status + ' ' + badPhoto.code, beforeFail, afterFail })
  assert.ok(badPhoto.status >= 400 && badPhoto.status < 500, 'an unknown photo id must be rejected')
  assert.deepEqual(afterFail, beforeFail, 'a failed acceptance must roll back the whole transaction')

  // 分组统计与库存守恒：全部门店当前库存合计 = 车辆总数，没有车同时挂在两家店。
  const totals = inventory().split(/\t/).map(Number)
  const split = rows(`SELECT COUNT(*) FROM (SELECT vehicle_id FROM vehicle_transfer WHERE status='COMPLETED'
    GROUP BY vehicle_id HAVING COUNT(DISTINCT to_store_id)>1) x`)[0][0]
  const overbooked = scalar(`SELECT COUNT(*) FROM (SELECT a.store_id,a.appointment_date,a.start_hour
    FROM return_appointment a JOIN store_time_slot t USING(store_id,start_hour) WHERE a.active_order IS NOT NULL
    GROUP BY a.store_id,a.appointment_date,a.start_hour,t.capacity HAVING COUNT(*)>t.capacity) x`)
  save('nfr36-groups', { results, totals, split, overbooked })
  assert.ok(totals[1] === 0, 'every car must belong to exactly one store')
  assert.equal(Number(split), 0, 'no car may complete transfers into two different stores under one order')
  assert.equal(overbooked, 0, 'no hour slot may exceed its capacity')
  console.log('NFR36 groups', JSON.stringify(results))
  console.log('NFR36 inventory total/withoutStore/listed/maintenance', totals)
}

// ---------- 入口 ----------

const operation = process.argv[2]
assert.ok(['seed', 'nfr29', 'nfr37', 'nfr34', 'nfr36', 'teardown', 'all'].includes(operation),
  'Expected seed, nfr29, nfr37, nfr34, nfr36, teardown or all')
if (operation !== 'teardown') save('environment', { ...environment(), operation, database: db, port, snapshot: snapshot() })
if (operation === 'seed') seed()
if (operation === 'teardown') teardown()
// 单场景异常只记账，不打断后续场景，保证一次运行能留下全部证据。
async function step(name, task) {
  try {
    await task()
  } catch (error) {
    failures.push({ name, bad: [{ error: String(error.message) }] })
    console.error('scenario', name, 'aborted:', error.message)
  }
}
if (operation === 'nfr29') await step('nfr29', nfr29)
if (operation === 'nfr37') await step('nfr37', nfr37)
if (operation === 'nfr34') {
  await step('nfr34-normal', () => nfr34('normal'))
  await step('nfr34-maintenance', () => nfr34('maintenance'))
}
if (operation === 'nfr36') await step('nfr36', nfr36)
if (operation === 'all') {
  seed()
  await step('nfr29', nfr29)
  await step('nfr37', nfr37)
  await step('nfr34-normal', () => nfr34('normal'))
  await step('nfr34-maintenance', () => nfr34('maintenance'))
  await step('nfr36', nfr36)
}
if (failures.length) {
  console.error('FAILED', JSON.stringify(failures, null, 2))
  process.exitCode = 1
} else console.log('ALL SCENARIOS PASSED')
