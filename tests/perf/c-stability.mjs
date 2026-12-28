import assert from 'node:assert/strict'
import { createWriteStream } from 'node:fs'
import { once } from 'node:events'
import { performance } from 'node:perf_hooks'
import {
  apiBase, assertPerfDatabase, dbName, decodeJwtPayload, env, jsonRequest, login, loginCredentials,
  outputDirectory, percentile, round, sleep, sql, stats, userPrefix, validatePrefix, writeJson, writeJsonLines,
} from './c-common.mjs'

/**
 * NFR23 / P04 的 C 负责阶段：50 并发持续执行 NFR22 的只读业务组合 30 分钟。
 * 每名虚拟用户有独立账号/令牌，每次业务请求前等待 250 ms；令牌到期前分 5 批重新登录并单列认证耗时。
 * 资源来自受管理员保护的 GET /api/v1/admin/monitor，原始业务样本仅存耗时/状态/假名编号，绝不保存令牌。
 */
assertPerfDatabase()
validatePrefix()
const { userPassword, adminUsername, adminPassword } = loginCredentials()
const clients = Number(env.PERF_STABILITY_CLIENTS || 50)
const durationSec = Number(env.PERF_STABILITY_SEC || 1800)
const refreshLeadSec = Number(env.PERF_REFRESH_LEAD_SEC ?? 360)
const refreshBatches = Number(env.PERF_REFRESH_BATCHES || 5)
const refreshGapSec = Number(env.PERF_REFRESH_GAP_SEC || 10)
const monitorEverySec = Number(env.PERF_MONITOR_SEC || 5)
const thinkMs = Number(env.PERF_THINK_MS ?? 250)
const progressSec = Number(env.PERF_PROGRESS_SEC || 60)
const errorRateLimit = Number(env.PERF_STABILITY_ERROR_PCT || 1)
const requireNonEmptyOrders = env.PERF_REQUIRE_NONEMPTY_ORDERS === 'true'
assert.ok(Number.isInteger(clients) && clients >= 2, 'PERF_STABILITY_CLIENTS 至少为 2')
assert.ok(Number.isFinite(durationSec) && durationSec > 0, 'PERF_STABILITY_SEC 非法')
assert.ok(Number.isInteger(refreshBatches) && refreshBatches >= 1 && refreshBatches <= clients, '刷新批次数非法')
assert.ok(refreshLeadSec >= 30, '令牌重新登录须至少提前 30 秒')
assert.ok(refreshLeadSec < durationSec && refreshLeadSec + (refreshBatches - 1) * refreshGapSec < durationSec,
  '刷新批次必须全部落在持续运行区间内')
assert.ok(Number.isFinite(monitorEverySec) && monitorEverySec >= 1 && monitorEverySec <= 60, '监测间隔非法')
assert.ok(Number.isFinite(thinkMs) && thinkMs >= 0, '思考时间非法')

// 配合 A 组正式数据时设 PERF_USER_PREFIX=perfuser；C 本地种子保持默认 perf。
const pattern = `^${userPrefix}[0-9]+$`
const accounts = sql(`SELECT id,username FROM user_account
  WHERE username REGEXP '${pattern}' AND role='USER' AND status='ACTIVE' ORDER BY username,id`)
  .split('\n').filter(Boolean).map(line => {
    const [id, username] = line.split('\t')
    return { id: Number(id), username }
  })
assert.ok(accounts.length >= clients, `至少需要 ${clients} 个有效账号，请先运行 c-seed.mjs`)
const stride = Math.max(1, Math.floor(accounts.length / clients))
const workers = Array.from({ length: clients }, (_, index) => ({
  id: index + 1, account: accounts[(index * stride) % accounts.length], token: null, requests: 0,
}))
assert.equal(new Set(workers.map(worker => worker.account.id)).size, clients, '虚拟用户必须使用不同账号')

const workerIds = workers.map(worker => worker.account.id).join(',')
const expectedOrders = new Map()
for (const line of sql(`SELECT user_id,COUNT(*) FROM rental_order
  WHERE user_id IN (${workerIds}) GROUP BY user_id`).split('\n').filter(Boolean)) {
  const [id, count] = line.split('\t')
  expectedOrders.set(Number(id), Number(count))
}
if (requireNonEmptyOrders) {
  const emptyUsers = workers.filter(worker => !expectedOrders.get(worker.account.id))
  assert.equal(emptyUsers.length, 0, 'P04 最大档快照要求每个虚拟用户的订单列表非空')
}

const output = outputDirectory('c-stability')
const startedAt = new Date().toISOString()
const requestStream = createWriteStream(output + '/requests.ndjson')
const authSamples = []
const monitorSamples = []
const operations = ['vehicles', 'calendar', 'quotes', 'orders']
const counters = Object.fromEntries(operations.map(op => [op, {
  total: 0, success: 0, technical: 0, unexpected: 0, latencies: [], nonEmptyOrders: 0,
}]))
let totalRequests = 0
let totalSuccess = 0
let technicalErrors = 0
let unexpectedResponses = 0
let vehiclesEmpty = 0
let tokenRefreshes = 0
let monitorFailures = 0

function validateAuth(response, worker) {
  if (response.error) return { ok: false, technical: true, reason: response.error }
  if (response.status >= 500) return { ok: false, technical: true, reason: 'HTTP_' + response.status }
  if (response.status !== 200 || response.payload?.code !== 'OK') {
    return { ok: false, technical: false, reason: 'HTTP_' + response.status + '_' + (response.payload?.code || 'NO_CODE') }
  }
  try {
    const data = response.payload.data
    assert.equal(data.user.id, String(worker.account.id))
    assert.equal(data.user.username, worker.account.username)
    assert.equal(data.user.role, 'USER')
    assert.equal(data.user.status, 'ACTIVE')
    assert.equal(Object.hasOwn(data.user, 'passwordHash'), false)
    assert.equal(Object.hasOwn(data.user, 'tokenVersion'), false)
    const claims = decodeJwtPayload(data.accessToken)
    assert.equal(claims.sub, String(worker.account.id))
    assert.equal(Number(claims.version), 0)
    assert.equal(claims.iss, 'driveflow')
    assert.ok(Number(claims.exp) * 1000 > Date.now())
    worker.token = data.accessToken
    return { ok: true, technical: false, reason: null }
  } catch (error) {
    return { ok: false, technical: false, reason: 'IDENTITY_CHECK: ' + error.message }
  }
}

async function authenticate(worker, phase) {
  const response = await login(worker.account.username, userPassword, 15_000)
  const check = validateAuth(response, worker)
  const sample = {
    phase, workerId: worker.id, ms: round(response.ms, 2), ok: check.ok, technical: check.technical,
    status: response.status, code: response.payload?.code ?? null, reason: check.reason,
  }
  authSamples.push(sample)
  return check.ok
}

console.log(`[P04] initial authentication: ${clients} independent accounts`)
const initialResults = await Promise.all(workers.map(worker => authenticate(worker, 'initial')))
assert.ok(initialResults.every(Boolean), '初始登录存在失败，无法开始稳定性运行')

function shanghaiToday(offsetDays = 0) {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  }).formatToParts(new Date(Date.now() + offsetDays * 86_400_000))
  const value = Object.fromEntries(parts.map(part => [part.type, part.value]))
  return `${value.year}-${value.month}-${value.day}`
}
const addDays = (date, days) => new Date(Date.parse(date + 'T00:00:00Z') + days * 86_400_000).toISOString().slice(0, 10)
const startDate = addDays(shanghaiToday(), 1)
const quoteEnd = addDays(startDate, 7)
const calendarEnd = addDays(startDate, 30)
const discovery = await jsonRequest('/vehicles?page=1&size=20', { token: workers[0].token })
assert.equal(discovery.status, 200, '无法发现性能测试车辆')
assert.equal(discovery.payload?.code, 'OK')
const firstVehicle = discovery.payload.data.items?.[0]
assert.ok(firstVehicle?.id && firstVehicle?.category, '性能测试库没有可用的上架车辆，请确认 DEMO_ENABLED 与快照数据')
const vehicleId = firstVehicle.id
const vehicleCategory = firstVehicle.category
const paths = {
  vehicles: `/vehicles?category=${encodeURIComponent(vehicleCategory)}&startDate=${startDate}&endDate=${quoteEnd}&page=1&size=20`,
  calendar: `/vehicles/${encodeURIComponent(vehicleId)}/calendar?startDate=${startDate}&endDate=${calendarEnd}`,
  quotes: '/quotes',
  orders: '/orders?page=1&size=20',
}

function validateBusiness(op, response, worker) {
  if (response.error) return { ok: false, technical: true, reason: response.error }
  if (response.status >= 500) return { ok: false, technical: true, reason: 'HTTP_' + response.status }
  if (response.status !== 200 || response.payload?.code !== 'OK') {
    return { ok: false, technical: false, reason: 'HTTP_' + response.status + '_' + (response.payload?.code || 'NO_CODE') }
  }
  try {
    const data = response.payload.data
    if (op === 'vehicles') {
      assert.ok(Array.isArray(data?.items), '车辆列表缺少 items')
      assert.ok(Number.isInteger(data.total) && data.total >= data.items.length)
      assert.ok(data.items.length <= 20)
      if (data.total > 0) assert.ok(data.items.length > 0)
      if (data.items.length === 0) vehiclesEmpty++
    } else if (op === 'calendar') {
      assert.ok(Array.isArray(data) && data.length === 30, '30 天日历长度不正确')
      assert.equal(data[0].date, startDate)
      assert.ok(data.every(day => typeof day.date === 'string' && typeof day.available === 'boolean'))
    } else if (op === 'quotes') {
      assert.ok(Array.isArray(data?.dailyAmounts) && data.dailyAmounts.length === 7, '七日试算明细不正确')
      assert.match(String(data.total), /^\d+\.\d{2}$/)
      assert.match(String(data.subtotal), /^\d+\.\d{2}$/)
      assert.ok(typeof data.quoteFingerprint === 'string' && data.quoteFingerprint.length > 0)
    } else if (op === 'orders') {
      assert.ok(Array.isArray(data?.items), '我的订单缺少 items')
      const expected = expectedOrders.get(worker.account.id) || 0
      assert.equal(data.total, expected, '本人订单总数与快照不一致')
      assert.equal(data.items.length, Math.min(20, expected), '本人订单分页条数与快照不一致')
      assert.ok(data.items.every(order => typeof order.id === 'string' && typeof order.orderNo === 'string'
        && typeof order.status === 'string' && typeof order.total === 'string'))
      if (data.total > 0) counters.orders.nonEmptyOrders++
    }
    return { ok: true, technical: false, reason: null }
  } catch (error) {
    return { ok: false, technical: false, reason: 'BUSINESS_CHECK: ' + error.message }
  }
}

let perfStartWall = 0
let perfDeadline = 0
let stopping = false
const monitorCredentials = { username: adminUsername, password: adminPassword }
let monitorToken = null
let monitorTokenExpires = 0
const monitorAuthSamples = []
async function ensureMonitorToken() {
  if (monitorToken && Date.now() < monitorTokenExpires - 60_000) return true
  const response = await login(monitorCredentials.username, monitorCredentials.password, 10_000)
  const valid = response.status === 200 && response.payload?.code === 'OK'
    && response.payload.data?.accessToken && response.payload.data?.user?.role === 'ADMIN'
  monitorAuthSamples.push({
    atSec: round((Date.now() - perfStartWall) / 1000, 2), ms: round(response.ms, 2), ok: Boolean(valid),
    status: response.status, code: response.payload?.code ?? null, technical: Boolean(response.error) || response.status >= 500,
  })
  if (valid) {
    monitorToken = response.payload.data.accessToken
    monitorTokenExpires = Date.parse(response.payload.data.expiresAt)
  }
  return Boolean(valid)
}

async function sampleMonitor() {
  const atMs = Date.now()
  try {
    if (!(await ensureMonitorToken())) throw new Error('管理员监测登录失败')
    const response = await jsonRequest('/admin/monitor', { token: monitorToken, timeoutMs: 8000 })
    if (response.status !== 200 || response.payload?.code !== 'OK') {
      throw new Error('MONITOR_HTTP_' + response.status + '_' + (response.payload?.code || 'NO_CODE'))
    }
    const data = response.payload.data
    return {
      ok: true, atSec: round((atMs - perfStartWall) / 1000, 2), ms: round(response.ms, 2),
      timestamp: data.timestamp, pid: data.process.pid, uptimeMs: data.process.uptimeMs,
      processPercent: data.cpu.processPercent, systemPercent: data.cpu.systemPercent,
      processTimeMs: data.cpu.processTimeMs,
      heapUsedBytes: data.memory.heapUsedBytes, heapCommittedBytes: data.memory.heapCommittedBytes,
      heapMaxBytes: data.memory.heapMaxBytes, nonHeapUsedBytes: data.memory.nonHeapUsedBytes,
      threadsLive: data.threads.live, threadsDaemon: data.threads.daemon, threadsPeak: data.threads.peak,
      poolActive: data.connectionPool.active, poolIdle: data.connectionPool.idle,
      poolTotal: data.connectionPool.total, poolAwaiting: data.connectionPool.awaiting,
      poolMax: data.connectionPool.max,
    }
  } catch (error) {
    monitorFailures++
    return { ok: false, atSec: round((atMs - perfStartWall) / 1000, 2), error: String(error.message || error) }
  }
}

async function workerLoop(worker) {
  let operationIndex = worker.id % operations.length
  const initialJitter = (worker.id * 37) % Math.max(1, thinkMs)
  if (initialJitter) await sleep(initialJitter)
  while (!stopping && Date.now() < perfDeadline) {
    if (thinkMs > 0) await sleep(thinkMs)
    if (stopping || Date.now() >= perfDeadline) break
    const op = operations[operationIndex++ % operations.length]
    const started = performance.now()
    const beforeSec = round((Date.now() - perfStartWall) / 1000, 3)
    const response = await jsonRequest(paths[op], {
      method: op === 'quotes' ? 'POST' : 'GET',
      token: worker.token,
      body: op === 'quotes' ? { vehicleId, startDate, endDate: quoteEnd } : undefined,
      timeoutMs: 10_000,
    })
    const elapsed = performance.now() - started
    const check = validateBusiness(op, response, worker)
    worker.requests++
    const record = {
      atSec: beforeSec, workerId: worker.id, op, ms: round(elapsed, 2), status: response.status,
      code: response.payload?.code ?? null, ok: check.ok, technical: check.technical, reason: check.reason,
    }
    const counter = counters[op]
    counter.total++
    totalRequests++
    if (check.ok) {
      counter.success++
      counter.latencies.push(record.ms)
      totalSuccess++
    } else if (check.technical) {
      counter.technical++
      technicalErrors++
    } else {
      counter.unexpected++
      unexpectedResponses++
    }
    if (!requestStream.write(JSON.stringify(record) + '\n')) await once(requestStream, 'drain')
  }
}

async function refreshScheduler() {
  const firstAt = perfStartWall + (durationSec - refreshLeadSec) * 1000
  for (let batch = 0; batch < refreshBatches; batch++) {
    const target = firstAt + batch * refreshGapSec * 1000
    const wait = target - Date.now()
    if (wait > 0) await sleep(wait)
    if (stopping) return
    const members = workers.filter(worker => (worker.id - 1) % refreshBatches === batch)
    console.log(`[P04] auth refresh batch ${batch + 1}/${refreshBatches}: ${members.length} accounts at ${round((Date.now() - perfStartWall) / 1000, 1)}s`)
    const outcomes = await Promise.all(members.map(worker => authenticate(worker, 'refresh')))
    tokenRefreshes += outcomes.filter(Boolean).length
  }
}

async function monitorLoop() {
  const intervalMs = monitorEverySec * 1000
  let nextAt = Date.now()
  while (Date.now() <= perfDeadline + intervalMs) {
    monitorSamples.push(await sampleMonitor())
    nextAt += intervalMs
    const wait = nextAt - Date.now()
    if (wait > 0) await sleep(wait)
    else nextAt = Date.now()
  }
}

perfStartWall = Date.now()
perfDeadline = perfStartWall + durationSec * 1000
console.log(JSON.stringify({
  requirement: 'NFR23 / P04-C', apiBase, database: dbName, clients, durationSec,
  thinkMs, vehicleId, vehicleCategory, startDate, quoteEnd, calendarEnd,
  refreshLeadSec, refreshBatches, refreshGapSec, monitorEverySec, output,
}))
const progressTimer = setInterval(() => {
  console.log(`[P04] progress ${round((Date.now() - perfStartWall) / 1000, 1)}/${durationSec}s requests=${totalRequests} success=${totalSuccess} technical=${technicalErrors} unexpected=${unexpectedResponses}`)
}, Math.max(1000, progressSec * 1000))
const monitors = monitorLoop()
const refresher = refreshScheduler()
const workerPromises = workers.map(workerLoop)
await Promise.all(workerPromises)
stopping = true
await refresher
await monitors
clearInterval(progressTimer)
await new Promise(resolveEnd => requestStream.end(resolveEnd))
const endedAt = new Date().toISOString()

const authSummary = {
  total: authSamples.length,
  success: authSamples.filter(sample => sample.ok).length,
  failures: authSamples.filter(sample => !sample.ok).length,
  technicalErrors: authSamples.filter(sample => sample.technical).length,
  initial: stats(authSamples.filter(s => s.phase === 'initial' && s.ok).map(s => s.ms), authSamples.filter(s => s.phase === 'initial').length, 1),
  refresh: stats(authSamples.filter(s => s.phase === 'refresh' && s.ok).map(s => s.ms), authSamples.filter(s => s.phase === 'refresh').length, 1),
  samples: authSamples,
}
const perOperation = {}
const allLatencies = []
for (const op of operations) {
  const c = counters[op]
  allLatencies.push(...c.latencies)
  perOperation[op] = {
    ...stats(c.latencies, c.total, durationSec),
    technicalErrors: c.technical, unexpectedErrors: c.unexpected,
    technicalErrorRatePercent: c.total ? round(100 * c.technical / c.total, 4) : 100,
    nonEmptyOrders: op === 'orders' ? c.nonEmptyOrders : undefined,
  }
}
const overallStats = stats(allLatencies, totalRequests, durationSec)
const technicalErrorRate = totalRequests ? round(100 * technicalErrors / totalRequests, 4) : 100

const goodMonitor = monitorSamples.filter(sample => sample.ok)
function measure(values) {
  const finite = values.filter(value => Number.isFinite(value)).sort((a, b) => a - b)
  if (!finite.length) return null
  return {
    min: round(finite[0]), mean: round(finite.reduce((a, b) => a + b, 0) / finite.length),
    p90: round(percentile(finite, 0.9)), max: round(finite.at(-1)),
  }
}
const pids = [...new Set(goodMonitor.map(sample => sample.pid))]
let uptimeMonotonic = true
for (let i = 1; i < goodMonitor.length; i++) {
  if (goodMonitor[i].uptimeMs <= goodMonitor[i - 1].uptimeMs) uptimeMonotonic = false
}
const resourceSummary = {
  requestedSamples: monitorSamples.length,
  successfulSamples: goodMonitor.length,
  failedSamples: monitorFailures,
  firstAtSec: goodMonitor[0]?.atSec ?? null,
  lastAtSec: goodMonitor.at(-1)?.atSec ?? null,
  pid: pids.length === 1 ? pids[0] : null,
  distinctPids: pids,
  uptimeFirstMs: goodMonitor[0]?.uptimeMs ?? null,
  uptimeLastMs: goodMonitor.at(-1)?.uptimeMs ?? null,
  restarted: pids.length !== 1 || !uptimeMonotonic,
  processCpuPercent: measure(goodMonitor.map(sample => sample.processPercent)),
  systemCpuPercent: measure(goodMonitor.map(sample => sample.systemPercent)),
  heapUsedBytes: measure(goodMonitor.map(sample => sample.heapUsedBytes)),
  heapCommittedBytes: measure(goodMonitor.map(sample => sample.heapCommittedBytes)),
  heapMaxBytes: goodMonitor[0]?.heapMaxBytes ?? null,
  nonHeapUsedBytes: measure(goodMonitor.map(sample => sample.nonHeapUsedBytes)),
  threadsLive: measure(goodMonitor.map(sample => sample.threadsLive)),
  threadsPeak: goodMonitor.at(-1)?.threadsPeak ?? null,
  poolActive: measure(goodMonitor.map(sample => sample.poolActive)),
  poolIdle: measure(goodMonitor.map(sample => sample.poolIdle)),
  poolTotal: measure(goodMonitor.map(sample => sample.poolTotal)),
  poolAwaiting: measure(goodMonitor.map(sample => sample.poolAwaiting)),
  poolMax: goodMonitor[0]?.poolMax ?? null,
  monitorAuth: {
    calls: monitorAuthSamples.length, failures: monitorAuthSamples.filter(sample => !sample.ok).length,
    samples: monitorAuthSamples,
  },
}
const actualSeconds = round((Date.parse(endedAt) - perfStartWall) / 1000, 3)
const passed = totalRequests > 0 && technicalErrorRate < errorRateLimit && unexpectedResponses === 0
  && authSummary.failures === 0 && monitorFailures === 0 && goodMonitor.length > 0
  && resourceSummary.restarted === false && actualSeconds >= durationSec
  && (!requireNonEmptyOrders || workers.every(worker => (expectedOrders.get(worker.account.id) || 0) > 0))
  && vehiclesEmpty === 0
const summary = {
  requirement: 'NFR23 / P04（C 负责的 50 并发持续阶段）',
  apiBase, database: dbName, startedAt, endedAt, actualSeconds,
  parameters: {
    clients, durationSec, thinkMs, refreshLeadSec, refreshBatches, refreshGapSec, monitorEverySec,
    errorRateLimitPercent: errorRateLimit, requireNonEmptyOrders,
    requestSequence: operations, workload: { vehicleId, vehicleCategory, startDate, quoteEnd, calendarEnd },
  },
  datasetSample: {
    accountsSelected: clients, accountsAvailable: accounts.length,
    orderRowsForSelectedWorkers: [...expectedOrders.values()].reduce((a, b) => a + b, 0),
    ordersPerWorkerMin: Math.min(...workers.map(worker => expectedOrders.get(worker.account.id) || 0)),
    ordersPerWorkerMax: Math.max(...workers.map(worker => expectedOrders.get(worker.account.id) || 0)),
  },
  overall: {
    ...overallStats, technicalErrors, unexpectedResponses, technicalErrorRatePercent: technicalErrorRate,
  },
  operations: perOperation,
  extra: { tokenRefreshes, vehiclesEmptyResponses: vehiclesEmpty },
  authentication: authSummary,
  monitoring: resourceSummary,
  passed,
}
writeJson(output, 'stability-summary.json', summary)
writeJsonLines(output, 'monitor.ndjson', monitorSamples)
console.table([{ scope: 'overall', ...overallStats, technicalErrors, unexpectedResponses, technicalErrorRatePercent: technicalErrorRate },
  ...Object.entries(perOperation).map(([op, result]) => ({ scope: op, ...result }))])
console.log(`[P04] final ${passed ? 'PASS' : 'FAIL'}: ${actualSeconds}s, requests=${totalRequests}, technical=${technicalErrors} (${technicalErrorRate}%), unexpected=${unexpectedResponses}, pid=${resourceSummary.pid}, restarts=${resourceSummary.restarted} -> ${output}`)
if (!passed) process.exitCode = 1
