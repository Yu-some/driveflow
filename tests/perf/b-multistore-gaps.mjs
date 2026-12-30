// B 组多门店专项收尾压测：NFR29 / NFR37 / NFR39 / NFR34 / NFR35。
// 仅访问本机隔离应用和隔离库；操作前请按 tests/perf/README.md 准备 driveflow_perf_a
// 并执行 `node tests/perf/multistore.mjs seed`。正式证据须使用默认参数（30s 预热、120s 采样、3 轮）。
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as pause } from 'node:timers/promises'
import { writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'
import { day, login } from './lab.mjs'
import { smoke, warm, seconds, rounds, save, summarize, environment, out } from './measure.mjs'

const env = process.env
const port = Number(env.PERF_PORT || 18239)
const base = `http://127.0.0.1:${port}/api/v1/`
const database = env.DB_NAME
assert.equal(database, 'driveflow_perf_a', 'Use the isolated driveflow_perf_a database')
assert.ok(env.DB_PASSWORD && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD)
assert.ok(env.MYSQL2_MODULE, 'Set MYSQL2_MODULE to the mysql2/promise module path')
const mysql = (await import(pathToFileURL(env.MYSQL2_MODULE).href)).default
const pool = mysql.createPool({
  host: '127.0.0.1', port: Number(env.DB_PORT), user: env.DB_USER || 'driveflow', password: env.DB_PASSWORD,
  database, waitForConnections: true, connectionLimit: 8, namedPlaceholders: false, timezone: 'Z'
})
async function q(statement, params = []) {
  for (let attempt = 0; ; attempt++) {
    try {
      return (await pool.query(statement, params))[0]
    } catch (error) {
      // 计时区间外恢复夹具时，后台请求可能持有相邻索引间隙；死锁回滚后重试恢复语句。
      if (!['ER_LOCK_DEADLOCK', 'ER_LOCK_WAIT_TIMEOUT'].includes(error.code) || attempt >= 4) throw error
      await pause(20 + Math.floor(Math.random() * 80))
    }
  }
}
const one = async (statement, params = []) => (await q(statement, params))[0]

const operations = ['nfr29', 'nfr37', 'nfr39', 'nfr34', 'nfr35']
const operation = process.argv[2]
assert.ok(operations.includes(operation), `Expected one of ${operations.join(', ')}`)
const allowFail = process.argv.includes('--allow-fail')

function transient(error) {
  return Boolean(error.technical) || /^HTTP 5\d\d/.test(error.message || '')
    || ['TimeoutError', 'AbortError', 'TypeError', 'SyntaxError'].includes(error.name)
}

async function call(path, token, method = 'GET', body, key) {
  const headers = {}
  if (token) headers.Authorization = 'Bearer ' + token
  let hasBody = body !== undefined
  if (hasBody) {
    headers['Content-Type'] = 'application/json'
    headers['Idempotency-Key'] = key || randomUUID()
  }
  let response
  try {
    response = await fetch(base + path, {
      method, headers, redirect: 'error', signal: AbortSignal.timeout(20000),
      body: hasBody ? JSON.stringify(body) : undefined
    })
  } catch (error) {
    error.technical = true
    throw error
  }
  const text = await response.text()
  let json
  try { json = JSON.parse(text) } catch {
    const error = new Error(`HTTP ${response.status} invalid JSON`)
    error.technical = response.status >= 500
    throw error
  }
  return { status: response.status, code: json.code, data: json.data, message: json.message }
}

async function api(path, token, method, body, key = randomUUID(), attempts = 3) {
  for (let attempt = 0; ; attempt++) {
    try {
      const result = await call(path, token, method || (body === undefined ? 'GET' : 'POST'), body, key)
      if (result.status >= 200 && result.status < 300 && result.code === 'OK') return result.data
      const error = new Error(`HTTP ${result.status} ${result.code || ''}`.trim())
      error.technical = result.status >= 500
      error.status = result.status
      error.code = result.code
      throw error
    } catch (error) {
      if (!transient(error) || attempt >= attempts - 1) throw error
      await pause(250 * (attempt + 1))
    }
  }
}

function sendTimed(op) {
  const started = performance.now()
  return call(op.path, op.token, op.method || (op.body === undefined ? 'GET' : 'POST'), op.body, op.key)
    .then(result => {
      const ms = performance.now() - started
      if (!(result.status >= 200 && result.status < 300 && result.code === 'OK')) {
        const error = new Error(`HTTP ${result.status} ${result.code || ''}`.trim())
        error.technical = result.status >= 500
        throw error
      }
      if (op.check) op.check(result.data)
      return { ms, data: result.data }
    })
    .catch(error => ({ ms: performance.now() - started, error: (error.message || error.name || 'error').slice(0, 180), technical: transient(error) }))
}

async function loginMany(names, admin = false) {
  const tokens = []
  for (let start = 0; start < names.length; start += 10) {
    const batch = names.slice(start, start + 10)
    tokens.push(...await Promise.all(batch.map(name => login(name, admin))))
  }
  return tokens
}

async function ensureAccounts() {
  for (let i = 0; i < 50; i++) {
    await q(`INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status,store_id)
             SELECT ?,password_hash,?, 'ADMIN','ACTIVE',? FROM user_account WHERE username='admin'`,
      [`perfstore${i}`, `Perf store admin ${i + 1}`, i + 1])
    await q(`INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status,store_id)
             SELECT ?,password_hash,?, 'ADMIN','ACTIVE',NULL FROM user_account WHERE username='admin'`,
      [`perfhq${i}`, `Perf HQ admin ${i}`])
  }
}

async function snapshot() {
  const row = await one(`SELECT (SELECT COUNT(*) FROM store) stores,
    (SELECT COUNT(*) FROM vehicle) vehicles,
    (SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'HIST%') historyRentals,
    (SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id WHERE o.order_no LIKE 'HIST%') historyAppointments,
    (SELECT COUNT(*) FROM return_appointment) appointments,
    (SELECT COUNT(*) FROM return_appointment WHERE active_order IS NOT NULL) activeAppointments`)
  return Object.fromEntries(Object.entries(row).map(([k, v]) => [k, Number(v)]))
}

async function assertSnapshot() {
  const s = await snapshot()
  assert.equal(s.stores, 100, 'P07 fixture must have 100 stores')
  assert.equal(s.vehicles, 1000, 'P07 fixture must have 1000 vehicles')
  assert.equal(s.historyRentals, 100000, 'P07/P03 history rentals must be 100000')
  assert.equal(s.historyAppointments, 100000, 'P07/P08 history return appointments must be 100000')
  console.log('snapshot', s)
  return s
}

async function loadRound(name, clients, label, limit, prepare) {
  const samples = []
  const warmFailures = []
  const started = performance.now()
  const sampling = started + warm * 1000
  const end = sampling + seconds * 1000
  const counters = { verified: 0, verifyFailed: 0, prepareRetries: 0 }
  await Promise.all(clients.map(async (client, index) => {
    let turn = 0
    while (true) {
      const op = await prepare(client, index, turn++)
      const sent = performance.now()
      if (sent >= end) break
      const result = await sendTimed(op)
      const sample = { label, i: index, ms: result.ms }
      if (result.error) {
        sample.error = result.error
        sample.technical = result.technical
      } else if (op.verify) {
        try {
          await op.verify(client, index, result.data)
          sample.verified = true
          counters.verified++
        } catch (error) {
          sample.error = 'VERIFY ' + (error.message || error.name || error)
          sample.technical = false
          counters.verifyFailed++
        }
      } else {
        sample.verified = true
        counters.verified++
      }
      if (sent >= sampling) samples.push(sample)
      else if (sample.error) warmFailures.push(sample)
    }
  }))
  const report = summarize(label, samples, seconds, limit)
  save(name, { report, samples, warmFailures, counters, sessions: clients.length, warm, seconds })
  console.table([report])
  return { report, samples, warmFailures, counters }
}

function assertRound(name, result) {
  if (allowFail) {
    assert.equal(result.report.technical, 0, `${name} had technical errors`)
    assert.equal(result.report.business, 0, `${name} had unexpected business errors`)
  } else {
    assert.ok(result.report.pass, `${name} did not pass: ${JSON.stringify(result.report)}`)
  }
  assert.equal(result.warmFailures.length, 0, `${name} had warmup failures: ${JSON.stringify(result.warmFailures.slice(0, 3))}`)
  assert.ok(result.report.success > 0, `${name} had no valid samples`)
  assert.equal(result.counters.verifyFailed, 0, `${name} had database/response verification failures`)
}

function markdownTable(reports) {
  const lines = ['| 场景 | 并发 | 请求数 | 成功 | 平均 ms | P90 ms | TPS | 技术错误率 | 业务错误 | 阈值 ms | 判定 |',
    '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |']
  for (const { name, report } of reports) {
    lines.push(`| ${name} | ${report.label} | ${report.n} | ${report.success} | ${report.mean} | ${report.p90} | ${report.tps} | ${report.errorPct}% | ${report.business} | ${report.limit} | ${report.pass ? 'PASS' : 'FAIL'} |`)
  }
  return lines.join('\n')
}

function writeReport(name, title, reports, details) {
  const file = join(out, name + '.md')
  const lines = [`# ${title}`, '', `- 时间：${new Date().toISOString()}`,
    `- 预热 ${warm}s，采样 ${seconds}s，重复 ${rounds} 轮${smoke ? '（--smoke 预演）' : ''}`,
    `- 环境：${JSON.stringify(environment())}`, '', markdownTable(reports), '']
  if (details) lines.push('## 数据核对', '', '```json', JSON.stringify(details, null, 2), '```', '')
  writeFileSync(file, lines.join('\n'))
  console.log('report', file)
}

async function nfr39() {
  const baseSnapshot = await assertSnapshot()
  const status = await q(`SELECT a.status status,COUNT(*) count FROM return_appointment a
    JOIN rental_order o ON o.id=a.order_id WHERE o.order_no LIKE 'HIST%' GROUP BY a.status ORDER BY a.status`)
  const result = {
    requirement: 'NFR39', snapshot: baseSnapshot,
    historyAppointmentsByStatus: status.map(row => ({ status: row.status, count: Number(row.count) })),
    note: '历史还车预约与历史租赁订单分别计数；P08 同规模快照上的提交/改约/撤销/审批见 A-多门店专项验收。'
  }
  save('nfr39-history-capacity', result)
  console.log(result)
}

async function slots(token, orderId, storeId, date) {
  return api(`orders/${orderId}/return-slots?storeId=${storeId}&date=${date}`, token)
}

function slotRemaining(data, hour) {
  return data.slots.find(slot => Number(slot.hour) === hour)?.remaining
}

async function submitAppointment(token, orderId, body) {
  return api(`orders/${orderId}/return-appointments`, token, 'POST', body)
}

async function nfr29() {
  const baseSnapshot = await assertSnapshot()
  await ensureAccounts()
  const date = day(4), otherDate = day(5), target = 1, hour = 10
  const rows = await q(`SELECT o.id,o.user_id,u.username,o.pickup_store_id FROM rental_order o
    JOIN user_account u ON u.id=o.user_id WHERE o.order_no IN ('MSA198','MSA199','MSA200','MSA201')
    ORDER BY o.order_no`)
  assert.equal(rows.length, 4)
  const clients = []
  for (const row of rows) clients.push({ id: Number(row.id), store: Number(row.pickup_store_id), username: row.username,
    token: await login(row.username) })
  const hq = await login('admin', true)
  const created = []
  const functional = { target, date, otherDate, hour, steps: {} }
  try {
    const first = clients[0], second = clients[1], third = clients[2], fourth = clients[3]
    const options0 = await slots(first.token, first.id, target, date)
    const options1 = await slots(second.token, second.id, target, date)
    functional.steps.initial = slotRemaining(options0, hour)
    assert.equal(slotRemaining(options0, hour), 3)
    const a0 = await submitAppointment(first.token, first.id, { storeId: target, date, hour, abnormal: false,
      note: 'NFR29 functional', fee: Number(options0.fee), previousId: null })
    created.push({ client: first, appointmentId: a0.appointment.id })
    const a1 = await submitAppointment(second.token, second.id, { storeId: target, date, hour, abnormal: false,
      note: 'NFR29 functional', fee: Number(options1.fee), previousId: null })
    created.push({ client: second, appointmentId: a1.appointment.id })
    await api(`admin/orders/${second.id}/return-appointments/${a1.appointment.id}/decision`, hq, 'POST',
      { decision: 'APPROVE', reason: null })
    const thirdAfterTwo = await slots(third.token, third.id, target, date)
    const ownFirst = await slots(first.token, first.id, target, date)
    const ownSecond = await slots(second.token, second.id, target, date)
    const otherDay = await slots(third.token, third.id, target, otherDate)
    functional.steps.afterPendingAndApproved = {
      thirdRemaining: slotRemaining(thirdAfterTwo, hour),
      firstOwnRemaining: slotRemaining(ownFirst, hour),
      secondOwnRemaining: slotRemaining(ownSecond, hour),
      otherDayThirdRemaining: slotRemaining(otherDay, hour)
    }
    assert.equal(slotRemaining(thirdAfterTwo, hour), 1)
    assert.equal(slotRemaining(ownFirst, hour), 2)
    assert.equal(slotRemaining(ownSecond, hour), 2)
    assert.equal(slotRemaining(otherDay, hour), 3)
    const options2 = await slots(third.token, third.id, target, date)
    const a2 = await submitAppointment(third.token, third.id, { storeId: target, date, hour, abnormal: false,
      note: 'NFR29 functional', fee: Number(options2.fee), previousId: null })
    created.push({ client: third, appointmentId: a2.appointment.id })
    const fourthAfterThree = await slots(fourth.token, fourth.id, target, date)
    functional.steps.afterFull = { fourthRemaining: slotRemaining(fourthAfterThree, hour) }
    assert.equal(slotRemaining(fourthAfterThree, hour), 0)
    const fullAttempt = await call(`orders/${fourth.id}/return-appointments`, fourth.token, 'POST',
      { storeId: target, date, hour, abnormal: false, note: 'NFR29 full test', fee: Number((await slots(fourth.token, fourth.id, target, date)).fee), previousId: null })
    functional.steps.fullAttempt = { status: fullAttempt.status, code: fullAttempt.code }
    assert.deepEqual([fullAttempt.status, fullAttempt.code], [409, 'SLOT_FULL'])
    try {
      await q(`UPDATE store_time_slot SET capacity=0 WHERE store_id=50 AND start_hour=17`)
      const paused = await slots(fourth.token, fourth.id, 50, date)
      functional.steps.paused = { storeId: 50, hour: 17, remaining: slotRemaining(paused, 17) }
      assert.equal(slotRemaining(paused, 17), 0)
    } finally {
      await q(`UPDATE store_time_slot SET capacity=3 WHERE store_id=50 AND start_hour=17`)
    }
  } finally {
    for (const item of created) {
      try {
        await api(`orders/${item.client.id}/return-appointments/${item.appointmentId}/cancel`, item.client.token, 'POST', {})
      } catch (error) { console.warn('cancel cleanup failed', item.client.id, error.message) }
    }
  }
  functional.afterCleanup = { activeAppointments: Number((await one(`SELECT COUNT(*) c FROM return_appointment WHERE active_order IS NOT NULL`)).c) }
  assert.equal(functional.afterCleanup.activeAppointments, 0)
  save('nfr29-functional', functional)
  console.log('NFR29 functional', functional)
  const perfRows = await q(`SELECT o.id,o.pickup_store_id,u.username FROM rental_order o
    JOIN user_account u ON u.id=o.user_id WHERE o.order_no LIKE 'MSA%' ORDER BY o.order_no LIMIT 100`)
  assert.equal(perfRows.length, 100)
  const names = perfRows.map(row => row.username)
  const tokens = await loginMany(names)
  const perfClients = perfRows.map((row, i) => ({ id: Number(row.id), store: Number(row.pickup_store_id), token: tokens[i], username: row.username }))
  const reports = []
  for (let round = 1; round <= rounds; round++) {
    const result = await loadRound(`nfr29-slots-${round}`, perfClients, 'slots', 300, async client => ({
      path: `orders/${client.id}/return-slots?storeId=${client.store}&date=${date}`,
      token: client.token, method: 'GET', key: randomUUID(),
      check: data => {
        assert.ok(Array.isArray(data.slots))
        assert.equal(data.slots.length, 9)
        for (const slot of data.slots) assert.ok(Number(slot.remaining) >= 0 && Number(slot.remaining) <= 3)
      }
    }))
    assertRound(`NFR29 round ${round}`, result)
    reports.push({ name: `nfr29-round${round}`, report: result.report })
  }
  const after = await snapshot()
  save('nfr29-summary', { requirement: 'NFR29', concurrency: 100, duration: seconds, rounds, functional, reports, before: baseSnapshot, after })
  writeReport('nfr29-summary', 'NFR29 还车余位独立压测（B 补齐）', reports, { functional, before: baseSnapshot, after })
}

async function expectedNetwork(today) {
  const rows = await q(`WITH live AS (
      SELECT vehicle_id,MAX(status='RENTING') AS renting FROM rental_order
      WHERE status='RENTING' OR (status IN ('APPROVED','PENDING') AND start_date='${today}')
      GROUP BY vehicle_id
    ), fleet AS (
      SELECT v.current_store_id AS store_id,COUNT(*) AS total,
        SUM(COALESCE(l.renting,0)) AS renting,SUM(l.vehicle_id IS NULL) AS free
      FROM vehicle v LEFT JOIN live l ON l.vehicle_id=v.id
      WHERE v.status='LISTED' GROUP BY v.current_store_id
    ), pickups AS (
      SELECT pickup_store_id AS store_id,COUNT(*) AS total FROM rental_order
      WHERE start_date='${today}' AND status='APPROVED' GROUP BY pickup_store_id
    ), due AS (
      SELECT return_store_id AS store_id,COUNT(*) AS total FROM rental_order
      WHERE end_date='${today}' AND status='RENTING' GROUP BY return_store_id
    ), returned AS (
      SELECT store_id,COUNT(*) AS total FROM handover WHERE kind='IN' GROUP BY store_id
    ), cross_returns AS (
      SELECT to_store_id AS store_id,COUNT(*) AS total FROM vehicle_transfer
      WHERE order_id IS NOT NULL GROUP BY to_store_id
    ), revenue AS (
      SELECT o.return_store_id AS store_id,SUM(p.paid_amount) AS total
      FROM settlement p JOIN rental_order o ON p.order_id=o.id GROUP BY o.return_store_id
    )
    SELECT s.id,s.name,s.city,COALESCE(f.total,0) AS fleet,COALESCE(f.renting,0) AS renting,
      COALESCE(f.free,0) AS free,COALESCE(p.total,0) AS pickups,COALESCE(d.total,0) AS due,
      COALESCE(r.total,0) AS returned,COALESCE(c.total,0) AS crossReturns,COALESCE(y.total,0) AS revenue
    FROM store s LEFT JOIN fleet f ON f.store_id=s.id LEFT JOIN pickups p ON p.store_id=s.id
      LEFT JOIN due d ON d.store_id=s.id LEFT JOIN returned r ON r.store_id=s.id
      LEFT JOIN cross_returns c ON c.store_id=s.id LEFT JOIN revenue y ON y.store_id=s.id
    ORDER BY revenue DESC,s.id`)
  return new Map(rows.map(row => [Number(row.id), {
    id: Number(row.id), name: row.name, city: row.city, fleet: Number(row.fleet),
    renting: Number(row.renting), free: Number(row.free), pickups: Number(row.pickups),
    due: Number(row.due), returned: Number(row.returned), crossReturns: Number(row.crossReturns),
    revenue: Number(row.revenue)
  }]))
}

function assertBranch(actual, expected) {
  assert.ok(expected, `unexpected branch ${actual.id}`)
  for (const key of ['fleet', 'renting', 'free', 'pickups', 'due', 'returned', 'crossReturns']) {
    assert.equal(Number(actual[key]), expected[key], `branch ${actual.id} ${key}`)
  }
  assert.ok(Math.abs(Number(actual.revenue) - expected.revenue) < 0.01, `branch ${actual.id} revenue`)
}

function assertNetwork(data, expected, storeId) {
  assert.ok(Array.isArray(data.branches))
  if (storeId !== null) {
    assert.equal(data.branches.length, 1, `store ${storeId} must see only itself`)
    assert.equal(Number(data.branches[0].id), storeId)
    assertBranch(data.branches[0], expected.get(storeId))
  } else {
    assert.equal(data.branches.length, 100, 'HQ must see 100 stores')
    assert.equal(new Set(data.branches.map(row => Number(row.id))).size, 100)
    for (const branch of data.branches) assertBranch(branch, expected.get(Number(branch.id)))
  }
}

async function nfr37() {
  const baseSnapshot = await assertSnapshot()
  await ensureAccounts()
  const storeTokens = await loginMany(Array.from({ length: 50 }, (_, i) => `perfstore${i}`), true)
  const hqTokens = await loginMany(Array.from({ length: 50 }, (_, i) => `perfhq${i}`), true)
  const storeClients = storeTokens.map((token, i) => ({ token, storeId: i + 1 }))
  const hqClients = hqTokens.map(token => ({ token }))
  const reports = []
  for (const [kind, clients, storeIdFn] of [['branch', storeClients, client => client.storeId],
    ['network', hqClients, () => null]]) {
    for (let round = 1; round <= rounds; round++) {
      const expected = await expectedNetwork(day(0))
      const result = await loadRound(`nfr37-${kind}-${round}`, clients, kind, 2000, async client => ({
        path: 'admin/network', token: client.token, method: 'GET', key: randomUUID(),
        check: data => assertNetwork(data, expected, storeIdFn(client))
      }))
      assertRound(`NFR37 ${kind} round ${round}`, result)
      reports.push({ name: `nfr37-${kind}-round${round}`, report: result.report })
    }
  }
  const after = await snapshot()
  save('nfr37-summary', { requirement: 'NFR37', concurrency: 50, duration: seconds, rounds, reports, before: baseSnapshot, after })
  writeReport('nfr37-summary', 'NFR37 门店与总部经营统计独立压测（B 补齐）', reports, { before: baseSnapshot, after })
}

const STORE_TOKENS = new Map()
const HQ_TOKENS = []

async function resetTransfersVehicles(vehicles = Array.from({ length: 50 }, (_, i) => 1001 + i)) {
  const values = vehicles.map(id => Number(id))
  await q(`DELETE FROM vehicle_transfer WHERE vehicle_id IN (${values.map(() => '?').join(',')})`, values)
  for (let i = 0; i < values.length; i++) {
    await q(`UPDATE vehicle SET current_store_id=?,status='LISTED' WHERE id=?`, [i + 1, values[i]])
  }
}

async function clearPendingTransfer(vehicleId) {
  const pending = await one(`SELECT id FROM vehicle_transfer WHERE vehicle_id=? AND status='PENDING'
    ORDER BY id DESC LIMIT 1`, [vehicleId])
  if (pending) await q(`UPDATE vehicle_transfer SET status='REJECTED' WHERE id=?`, [pending.id])
}

async function nfr35() {
  const baseSnapshot = await assertSnapshot()
  await ensureAccounts()
  const storeTokens = await loginMany(Array.from({ length: 50 }, (_, i) => `perfstore${i}`), true)
  const hqTokens = await loginMany(Array.from({ length: 50 }, (_, i) => `perfhq${i}`), true)
  storeTokens.forEach((token, i) => STORE_TOKENS.set(i + 1, token))
  HQ_TOKENS.push(...hqTokens)
  const vehicles = Array.from({ length: 50 }, (_, i) => 1001 + i)
  const vehicleRows = await q(`SELECT id,current_store_id,status FROM vehicle WHERE id BETWEEN 1001 AND 1050 ORDER BY id`)
  assert.equal(vehicleRows.length, 50)
  for (let i = 0; i < 50; i++) {
    assert.equal(Number(vehicleRows[i].id), vehicles[i])
    assert.equal(Number(vehicleRows[i].current_store_id), i + 1)
    assert.equal(vehicleRows[i].status, 'LISTED')
  }
  const active = Number((await one(`SELECT COUNT(*) c FROM rental_order WHERE status IN ('PENDING','APPROVED','RENTING') AND vehicle_id BETWEEN 1001 AND 1050`)).c)
  assert.equal(active, 0)
  await resetTransfersVehicles(vehicles)
  const reports = []
  const branchResults = {}
  const onlyBranches = env.NFR35_BRANCHES ? env.NFR35_BRANCHES.split(',').map(value => value.trim()).filter(Boolean) : null
  for (const branch of ['submit', 'reject', 'approve'].filter(branch => !onlyBranches || onlyBranches.includes(branch))) {
    for (let round = 1; round <= rounds; round++) {
      await resetTransfersVehicles(vehicles)
      const clients = vehicles.map((vehicleId, i) => ({ vehicleId, origStore: i + 1, currentStore: i + 1,
        hqToken: HQ_TOKENS[i] }))
      const targetFor = c => c.origStore === 1 ? 2 : 1
      let prepare
      if (branch === 'submit') {
        prepare = async c => {
          await clearPendingTransfer(c.vehicleId)
          const target = targetFor(c)
          return { path: 'admin/transfers', token: STORE_TOKENS.get(c.origStore), method: 'POST',
            body: { vehicleId: c.vehicleId, toStoreId: target }, key: randomUUID(),
            check: data => assert.equal(data, 'PENDING'),
            verify: async () => {
              const row = await one(`SELECT from_store_id,to_store_id,status FROM vehicle_transfer WHERE vehicle_id=? ORDER BY id DESC LIMIT 1`, [c.vehicleId])
              assert.equal(row.status, 'PENDING')
              assert.equal(Number(row.from_store_id), c.origStore)
              assert.equal(Number(row.to_store_id), target)
              const vehicle = await one(`SELECT current_store_id,status FROM vehicle WHERE id=?`, [c.vehicleId])
              assert.equal(Number(vehicle.current_store_id), c.origStore)
              assert.equal(vehicle.status, 'LISTED')
            } }
        }
      } else {
        prepare = async c => {
          await clearPendingTransfer(c.vehicleId)
          if (branch === 'approve') {
            const vehicle = await one(`SELECT current_store_id FROM vehicle WHERE id=?`, [c.vehicleId])
            c.currentStore = Number(vehicle.current_store_id)
          }
          const target = branch === 'approve'
            ? (c.currentStore === c.origStore ? targetFor(c) : c.origStore)
            : targetFor(c)
          assert.ok(STORE_TOKENS.get(c.currentStore), `no store admin token for store ${c.currentStore}`)
          await api('admin/transfers', STORE_TOKENS.get(c.currentStore), 'POST',
            { vehicleId: c.vehicleId, toStoreId: target }, randomUUID())
          const pending = await one(`SELECT id FROM vehicle_transfer WHERE vehicle_id=? AND status='PENDING' ORDER BY id DESC LIMIT 1`, [c.vehicleId])
          assert.ok(pending, 'prepare did not create a pending transfer')
          const id = Number(pending.id)
          return { path: `admin/transfers/${id}/decision`, token: c.hqToken, method: 'POST',
            body: { approve: branch === 'approve' }, key: randomUUID(),
            check: data => assert.equal(Number(data), id),
            verify: async () => {
              const row = await one(`SELECT status,from_store_id,to_store_id FROM vehicle_transfer WHERE id=?`, [id])
              assert.equal(row.status, branch === 'approve' ? 'COMPLETED' : 'REJECTED')
              const vehicle = await one(`SELECT current_store_id,status FROM vehicle WHERE id=?`, [c.vehicleId])
              assert.equal(Number(vehicle.current_store_id), branch === 'approve' ? target : c.origStore)
              assert.equal(vehicle.status, 'LISTED')
              if (branch === 'approve') c.currentStore = target
            } }
        }
      }
      const name = `nfr35-${branch}-${round}`
      const result = await loadRound(name, clients, branch, 1000, prepare)
      assertRound(`${name}`, result)
      if (branch === 'approve') {
        const moved = await q(`SELECT id,current_store_id FROM vehicle WHERE id BETWEEN 1001 AND 1050 ORDER BY id`)
        for (let i = 0; i < 50; i++) {
          assert.equal(Number(moved[i].current_store_id), clients[i].currentStore, `vehicle ${moved[i].id} location`)
        }
      } else {
        const unchanged = await one(`SELECT COUNT(*) c FROM vehicle WHERE id BETWEEN 1001 AND 1050 AND current_store_id=id-1000`)
        assert.equal(Number(unchanged.c), 50, 'submit/reject must not move vehicle')
      }
      reports.push({ name, report: result.report })
    }
    branchResults[branch] = reports.filter(row => row.name.startsWith(`nfr35-${branch}-`))
  }
  await resetTransfersVehicles(vehicles)
  const after = await snapshot()
  save('nfr35-summary', { requirement: 'NFR35', concurrency: 50, duration: seconds, rounds, reports, branches: branchResults, before: baseSnapshot, after })
  writeReport('nfr35-summary', 'NFR35 车辆调度申请/确认/拒绝独立压测（B 补齐）', reports, { before: baseSnapshot, after })
}

const TINY_PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=', 'base64')

async function uploadHandoverPhoto(token, filename) {
  const form = new FormData()
  form.append('scope', 'HANDOVER')
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), filename)
  const response = await fetch(base + 'files', {
    method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form,
    signal: AbortSignal.timeout(20000)
  })
  const result = await response.json()
  assert.equal(response.status, 201, `upload HTTP ${response.status} ${result.code}`)
  assert.equal(result.code, 'OK')
  assert.match(result.data.id, /^[1-9][0-9]*$/)
  return result.data.id
}

async function resetNfr34(c) {
  await q(`DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
           WHERE h.order_id=? AND h.kind='IN'`, [c.id])
  await q(`DELETE FROM handover WHERE order_id=? AND kind='IN'`, [c.id])
  await q(`DELETE FROM vehicle_transfer WHERE order_id=?`, [c.id])
  await q(`DELETE FROM order_event WHERE order_id=? AND action='RETURN'`, [c.id])
  await q(`UPDATE return_appointment SET status='APPROVED',abnormal=?,reason=NULL,reviewer_id=NULL WHERE id=?`,
    [c.abnormal ? 1 : 0, c.appointmentId])
  await q(`UPDATE rental_order SET status='RENTING',overdue_amount=0,bill_no=NULL,
           final_bill_snapshot=NULL,bill_frozen_at=NULL WHERE id=?`, [c.id])
  await q(`UPDATE vehicle SET current_store_id=?,status='LISTED' WHERE id=?`, [c.origStore, c.vehicleId])
  await q(`DELETE FROM vehicle_status_history WHERE vehicle_id=? AND status<>'LISTED'`, [c.vehicleId])
  await q(`UPDATE vehicle_status_history SET valid_to=NULL WHERE vehicle_id=? AND status='LISTED'`, [c.vehicleId])
}

async function verifyNfr34(c, maintenance) {
  const row = await one(`SELECT o.status orderStatus,o.bill_no billNo,
    (SELECT current_store_id FROM vehicle WHERE id=o.vehicle_id) currentStore,
    (SELECT status FROM vehicle WHERE id=o.vehicle_id) vehicleStatus,
    (SELECT status FROM return_appointment WHERE id=?) apptStatus,
    (SELECT COUNT(*) FROM handover WHERE order_id=o.id AND kind='IN') inCount,
    (SELECT COUNT(*) FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
      WHERE h.order_id=o.id AND h.kind='IN') photoCount,
    (SELECT COUNT(*) FROM vehicle_transfer WHERE order_id=o.id) transferCount,
    (SELECT COUNT(*) FROM order_event WHERE order_id=o.id AND action='RETURN') returnEvents
    FROM rental_order o WHERE o.id=?`, [c.appointmentId, c.id])
  assert.equal(row.orderStatus, 'RETURNED')
  assert.ok(row.billNo, 'bill_no must be frozen on return')
  assert.equal(Number(row.currentStore), c.target)
  assert.equal(row.vehicleStatus, maintenance ? 'MAINTENANCE' : 'LISTED')
  assert.equal(row.apptStatus, 'COMPLETED')
  assert.equal(Number(row.inCount), 1)
  assert.equal(Number(row.photoCount), 1)
  assert.equal(Number(row.transferCount), 1)
  assert.equal(Number(row.returnEvents), 1)
  const transfer = await one(`SELECT from_store_id,to_store_id,status FROM vehicle_transfer WHERE order_id=?`, [c.id])
  assert.equal(Number(transfer.from_store_id), c.origStore)
  assert.equal(Number(transfer.to_store_id), c.target)
  assert.equal(transfer.status, 'COMPLETED')
}

async function nfr34() {
  const baseSnapshot = await assertSnapshot()
  await ensureAccounts()
  const hqTokens = await loginMany(Array.from({ length: 50 }, (_, i) => `perfhq${i}`), true)
  const rows = await q(`SELECT o.id,o.vehicle_id,o.pickup_store_id,u.username FROM rental_order o
    JOIN user_account u ON u.id=o.user_id WHERE o.order_no LIKE 'MSA%' ORDER BY o.order_no LIMIT 50`)
  assert.equal(rows.length, 50)
  const date = day(4)
  const clients = []
  for (let i = 0; i < 50; i++) {
    const row = rows[i]
    const username = row.username
    const token = await login(username)
    const id = Number(row.id), vehicleId = Number(row.vehicle_id), origStore = Number(row.pickup_store_id)
    const target = origStore === 100 ? 1 : origStore + 1
    const hour = 9 + (i % 9)
    const existing = await one(`SELECT id FROM return_appointment WHERE order_id=? ORDER BY id DESC LIMIT 1`, [id])
    assert.equal(existing, undefined, 'NFR34 expects a fresh snapshot without existing return appointments')
    const options = await slots(token, id, target, date)
    const fee = Number(options.fee)
    const submitted = await submitAppointment(token, id, { storeId: target, date, hour, abnormal: false,
      note: 'NFR34 perf fixture', fee, previousId: null })
    const appointmentId = Number(submitted.appointment.id)
    await api(`admin/orders/${id}/return-appointments/${appointmentId}/decision`, hqTokens[i], 'POST',
      { decision: 'APPROVE', reason: null })
    const photoId = await uploadHandoverPhoto(hqTokens[i], `nfr34-${i}.png`)
    const check = await one(`SELECT o.status,o.return_store_id,o.relocation_fee,a.status apptStatus
      FROM rental_order o JOIN return_appointment a ON a.id=? WHERE o.id=?`, [appointmentId, id])
    assert.equal(check.status, 'RENTING')
    assert.equal(Number(check.return_store_id), target)
    assert.equal(check.apptStatus, 'APPROVED')
    clients.push({ id, vehicleId, origStore, target, username, token, hqToken: hqTokens[i],
      photoId, appointmentId, hour, abnormal: false })
  }
  const reports = []
  for (const [branch, maintenance] of [['normal', false], ['maintenance', true]]) {
    for (const c of clients) c.abnormal = maintenance
    await Promise.all(clients.map(resetNfr34))
    for (let round = 1; round <= rounds; round++) {
      await Promise.all(clients.map(resetNfr34))
      const result = await loadRound(`nfr34-${branch}-${round}`, clients, branch, 1500, async (client, index) => {
        await resetNfr34(client)
        return { path: `admin/orders/${client.id}/return`, token: client.hqToken, method: 'POST',
          body: { mileageKm: 120 + index, condition: 'NFR34 perf return', photoIds: [client.photoId], maintenance },
          key: randomUUID(),
          check: data => assert.equal(data.status, 'RETURNED'),
          verify: async () => verifyNfr34(client, maintenance) }
      })
      assertRound(`NFR34 ${branch} round ${round}`, result)
      reports.push({ name: `nfr34-${branch}-round${round}`, report: result.report })
    }
  }
  const after = await snapshot()
  save('nfr34-summary', { requirement: 'NFR34', concurrency: 50, duration: seconds, rounds, reports, before: baseSnapshot, after })
  writeReport('nfr34-summary', 'NFR34 跨店验收入库独立压测（B 补齐）', reports, { before: baseSnapshot, after })
}

try {
  if (operation === 'nfr29') await nfr29()
  else if (operation === 'nfr37') await nfr37()
  else if (operation === 'nfr39') await nfr39()
  else if (operation === 'nfr34') await nfr34()
  else if (operation === 'nfr35') await nfr35()
} finally {
  await pool.end()
}
