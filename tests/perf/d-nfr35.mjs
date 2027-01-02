// D · NFR35 跨店调度：申请、确认、拒绝的时延与台账核对。
// 口径按 docs/05-系统测试报告/测试计划与用例.md：50 并发，预热 30 秒、采样 120 秒、重复 3 轮，
// 各项 P90 ≤ 1,000 ms、技术错误率低于 1%。
// 每批在计时区间外恢复车辆与调拨单，再同步放行 50 个独立总部会话；批末逐条核对调度单唯一性、
// 起点与终点、资产归属、车辆当前位置、车队规模与 moved_at。只连本机隔离库，不碰业务库 driveflow。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { environment, rounds, save, seconds, smoke, summarize, warm } from './measure.mjs'

const env = process.env
const port = Number(env.PERF_PORT || 18249)
const db = env.DB_NAME || 'driveflow_test'
assert.ok(db !== 'driveflow', 'Use the isolated database, not the application database')
assert.ok(env.DB_PASSWORD && env.DEMO_ADMIN_PASSWORD && env.DEMO_USER_PASSWORD)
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

const cases = { 'transfer-submit': 1000, 'transfer-confirm': 1000, 'transfer-reject': 1000 }
const selected = process.argv.find(argument => argument.startsWith('--case='))?.split('=')[1]
assert.ok(!selected || Object.hasOwn(cases, selected), 'Unknown NFR35 scenario')

const fleetSize = scalar('SELECT COUNT(*) FROM vehicle')
assert.equal(fleetSize, 1000, 'Run the isolated multi-store seed first')
assert.equal(scalar("SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'MSA%'"), 202,
  'Run the isolated multi-store seed first')
save('nfr35-environment', { ...environment(), fleetSize, concurrency: 50 })

// 50 个独立总部会话：账号口令沿用 admin，不带门店归属，因此可对任意门店发起与审批调拨。
sql(`INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status)
  SELECT CONCAT('p09hq',s.id-1),u.password_hash,'P09 operator','ADMIN','ACTIVE'
  FROM store s JOIN user_account u ON u.username='admin' WHERE s.id<=50`)
const tokens = []
for (let start = 0; start < 50; start += 10) {
  tokens.push(...await Promise.all(Array.from({ length: 10 }, (_, n) => login('p09hq' + (start + n), true))))
}
assert.equal(new Set(tokens).size, 50, 'Need 50 independent sessions')

let passed = true
for (const [label, limit] of Object.entries(cases).filter(([name]) => !selected || selected === name)) {
  const fixture = transferFixture(label.slice('transfer-'.length))
  for (let round = 1; round <= rounds; round++) {
    const result = await run(label, fixture, limit)
    save(`nfr35-${label}-${round}`, result)
    console.log(JSON.stringify({ round, ...result.summary, matchedBatches: result.matchedBatches, batches: result.batches }))
    passed &&= result.summary.pass
  }
  fixture.reset()
  fixture.clear()
}
if (!passed) process.exitCode = 1

async function run(label, fixture, limit) {
  const samples = []
  let batches = 0
  let matchedBatches = 0
  let preparationMs = 0
  let sampledBatches = 0
  let warmFailures = 0
  const begin = performance.now()
  const warmEnd = begin + warm * 1000
  const end = warmEnd + seconds * 1000
  while (performance.now() < end) {
    const prep = performance.now()
    const commands = fixture.reset()
    // 留出准备间隔，再同步放行 50 个已登录的独立会话。
    await new Promise(resolve => setTimeout(resolve, 250))
    const sent = performance.now()
    preparationMs += sent - prep
    if (sent >= end) break
    const batch = await Promise.all(commands.map(async ([path, body], index) => {
      const start = performance.now()
      try {
        const result = await api(path, tokens[index], body)
        const ms = performance.now() - start
        fixture.check(result.data, index)
        return { ms }
      } catch (error) {
        return { ms: performance.now() - start, error: String(error.message).slice(0, 160),
          technical: /^HTTP 5/.test(error.message) || ['TypeError', 'TimeoutError', 'AbortError'].includes(error.name) }
      }
    }))
    const matched = fixture.verify()
    batches++
    if (matched) matchedBatches++
    if (sent >= warmEnd) {
      sampledBatches++
      samples.push(...batch)
    } else warmFailures += batch.filter(sample => sample.error).length
  }
  const summary = summarize(label, samples, seconds, limit)
  summary.pass &&= batches === matchedBatches && warmFailures === 0 && sampledBatches > 0
  return { summary, samples, warm, seconds, sessions: tokens.length, batches, sampledBatches, matchedBatches, warmFailures,
    preparationMs: Math.round(preparationMs), checks: fixture.checks }
}

// 50 台可调拨车辆（车辆库 1001-1200 区间，无活跃订单），每台目标店取 1+MOD(所在店,100)。
function transferFixture(action) {
  const data = rows(`SELECT id,current_store_id,1+MOD(current_store_id,100)
    FROM vehicle WHERE id BETWEEN 1001 AND 1200 AND status='LISTED'
      AND NOT EXISTS(SELECT 1 FROM rental_order WHERE vehicle_id=vehicle.id AND status IN ('PENDING','APPROVED','RENTING'))
    ORDER BY id LIMIT 50`).map(row => row.map(Number))
  assert.equal(data.length, 50, 'Need 50 idle listed vehicles for transfer fixtures')
  const ids = data.map(item => item[0]).join(',')
  const creator = scalar("SELECT id FROM user_account WHERE username='admin'")
  let pendingIds = []
  function reset() {
    const original = `CASE id ${data.map(([id, from]) => `WHEN ${id} THEN ${from}`).join(' ')} END`
    sql(`START TRANSACTION;
      DELETE FROM vehicle_transfer WHERE vehicle_id IN (${ids}) AND order_id IS NULL;
      UPDATE vehicle SET current_store_id=${original} WHERE id IN (${ids});
      ${action !== 'submit' ? `INSERT INTO vehicle_transfer(vehicle_id,from_store_id,to_store_id,operator_id,status)
         VALUES ${data.map(([id, from, to]) => `(${id},${from},${to},${creator},'PENDING')`).join(',')};` : ''}
      COMMIT;`)
    if (action === 'submit') return data.map(([vehicleId, , toStoreId]) => ['admin/transfers', { vehicleId, toStoreId }])
    pendingIds = rows(`SELECT id FROM vehicle_transfer WHERE vehicle_id IN (${ids}) AND status='PENDING'
      ORDER BY vehicle_id`).map(([id]) => String(id))
    assert.equal(pendingIds.length, data.length, 'Pending transfer fixtures incomplete')
    return pendingIds.map(id => [`admin/transfers/${id}/decision`, { approve: action === 'confirm' }])
  }
  const status = { submit: 'PENDING', confirm: 'COMPLETED', reject: 'REJECTED' }[action]
  return {
    reset,
    // 收尾：把夹具车辆与调拨单恢复原状，避免影响后续场景。
    clear: () => { sql(`DELETE FROM vehicle_transfer WHERE vehicle_id IN (${ids}) AND order_id IS NULL`) },
    check: (response, index) => {
      if (action === 'submit') assert.equal(response, status)
      else assert.equal(String(response), pendingIds[index])
    },
    verify: () => {
      const actual = rows(`SELECT t.vehicle_id,t.from_store_id,t.to_store_id,v.current_store_id,v.home_store_id,
          t.status='${status}',t.moved_at IS NOT NULL
        FROM vehicle_transfer t JOIN vehicle v ON v.id=t.vehicle_id
        WHERE t.vehicle_id IN (${ids}) AND t.order_id IS NULL ORDER BY t.vehicle_id`).map(row => row.map(Number))
      return scalar('SELECT COUNT(*) FROM vehicle') === fleetSize
        && actual.length === data.length && actual.every(([id, from, to, current, home, state, moved], index) =>
          id === data[index][0] && from === data[index][1] && to === data[index][2] && home === from && state === 1
          && current === (action === 'confirm' ? to : from) && moved === (action === 'confirm' ? 1 : 0))
    },
    checks: ['unique transfer', 'origin and destination', 'asset ownership', 'fleet size', 'move timestamp']
  }
}
