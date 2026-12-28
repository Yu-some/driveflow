// D 模块 P02 本机压测：出车交接 / 还车交接 / 结算 / 经营统计 / 事件追溯。
// 复用 A 的下单 + 管理员审批流程把订单推到待取车状态，再依次推进到已出租、已还车、已结算。
// 仅访问本机 127.0.0.1，使用隔离库；不提交凭据、日志、TSV、JTL 或完整仪表盘。
import { execFileSync } from 'node:child_process'
import { writeFileSync, mkdirSync, unlinkSync } from 'node:fs'
import { resolve, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import assert from 'node:assert/strict'
import { summarize } from './summary.mjs'

const env = process.env
const port = Number(env.PERF_PORT || 18103)
const database = env.PERF_DB || 'driveflow_test'
const here = fileURLToPath(new URL('.', import.meta.url))
const output = resolve(env.PERF_OUT || 'server/target/perf', 'handover-' + Date.now())
mkdirSync(output, { recursive: true })
console.log(output)

const sql = query => execFileSync(env.MYSQL || 'mysql', ['--no-defaults', '--host=127.0.0.1',
  '--port=' + Number(env.DB_PORT || 3306), '-u', env.DB_USER || 'driveflow', '-N', '-B', database, '-e', query],
  { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()

async function post(path, body, token) {
  const response = await fetch('http://127.0.0.1:' + port + '/api/v1/' + path, {
    method: 'POST', redirect: 'error', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': randomUUID(),
      ...(token ? { Authorization: 'Bearer ' + token } : {}) }, body: JSON.stringify(body),
  })
  const result = await response.json()
  assert.equal(result.code, 'OK', path + ': ' + result.code)
  return result.data
}

async function get(path, token) {
  const response = await fetch('http://127.0.0.1:' + port + '/api/v1/' + path, {
    method: 'GET', redirect: 'error', headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}) },
  })
  const result = await response.json()
  assert.equal(result.code, 'OK', path + ': ' + result.code)
  return result.data
}

const login = async (username, admin = false) =>
  (await post('auth/login', { username, password: admin ? env.DEMO_ADMIN_PASSWORD : env.DEMO_USER_PASSWORD })).accessToken

const TINY_PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=', 'base64')
async function uploadHandoverPhoto(token, name) {
  const form = new FormData()
  form.append('scope', 'HANDOVER')
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch('http://127.0.0.1:' + port + '/api/v1/files', {
    method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form,
  })
  const result = await response.json()
  assert.equal(response.status, 201, 'upload: HTTP ' + response.status + ' ' + result.code)
  assert.equal(result.code, 'OK')
  assert.ok(Number.isSafeInteger(result.data.id), 'uploaded file id must be integer')
  assert.equal(result.data.scope, 'HANDOVER')
  assert.equal(result.data.mimeType, 'image/png')
  return String(result.data.id)
}

const day = n => new Date(Date.now() + (8 + n * 24) * 3600000).toISOString().slice(0, 10)

// 造一台独立车辆，避免多笔订单在同一台车上冲突；口径与 consistency 场景一致。
function cloneCar(tag, i) {
  const car = sql(`INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
    SELECT 'D${tag}${i}',brand,model,category,seats,daily_price,status FROM vehicle WHERE id=101;
    SELECT LAST_INSERT_ID()`)
  assert.match(car, /^[1-9]\d*$/)
  return car
}

async function prepare(n) {
  const driver = await login('driver')
  const admin = await login('admin', true)
  const tag = randomUUID().slice(0, 8)

  const ids = []
  const photoIds = []
  for (let i = 0; i < n; i++) {
    const car = cloneCar(tag, i)
    // 出车只允许在取车日当天办理，故起租日取今天；每单独立车辆避免占用冲突。
    const dates = { vehicleId: car, startDate: day(0), endDate: day(7) }
    const quote = await post('quotes', dates, driver)
    const order = await post('orders', { ...dates, quoteFingerprint: quote.quoteFingerprint }, driver)
    await post('admin/orders/' + order.id + '/decision', { decision: 'APPROVE', reason: '资料已核对' }, admin)
    ids.push(order.id)
    // 每单使用一次真实管理员上传，走与生产相同的 POST /files 与磁盘落盘；不使用伪造表记录。
    photoIds.push(await uploadHandoverPhoto(admin, `perf-handover-${tag}-${i}.png`))
  }
  return { driver, admin, ids, photoIds }
}

function measure(name, clients, rows, method, scenario, thresholdMs) {
  const data = join(output, 'input.tsv')
  const result = join(output, name + '.jtl')
  writeFileSync(data, rows.map(row => row.join('\t')).join('\n') + '\n', { mode: 0o600 })
  try {
    execFileSync(join(env.JAVA_HOME, 'bin', 'java'), ['-Xmx512m', '-jar', join(env.JMETER_HOME, 'bin', 'ApacheJMeter.jar'),
      '-n', '-t', join(here, 'handover.jmx'), '-l', result, '-j', join(output, name + '.log'),
      '-Jdata=' + data, '-Jport=' + port, '-Jclients=' + clients, '-Jscenario=' + scenario,
      '-Jmethod=' + method, '-Jduration=151', '-Jjmeter.save.saveservice.print_field_names=true'],
      { cwd: output, stdio: 'inherit', timeout: (151 + 120) * 1000 })
  } finally { unlinkSync(data) }
  const stats = summarize(result, false)
  for (const row of stats) {
    row.thresholdMs = thresholdMs
    row.withinP90 = row.p90 <= thresholdMs
    row.withinErrorRate = row.errorPct < 1
  }
  console.table(stats)
  writeFileSync(join(output, name + '.json'), JSON.stringify(stats, null, 2))
  return stats
}

const n = Number(env.PERF_ORDERS || 50)
const prep = await prepare(n)
console.log('prepared', prep.ids.length, 'approved orders,', prep.photoIds.length, 'really uploaded handover photos')

// NFR15 出车交接：50 并发，P90 ≤ 1000ms。
const checkoutRows = prep.ids.map((id, i) => [prep.admin, randomUUID(), 'admin/orders/' + id + '/checkout',
  JSON.stringify({ mileageKm: 12000 + Number(id), condition: '出车车况良好', photoIds: [prep.photoIds[i]] }), '-', '-'])
const checkout = measure('checkout', n, checkoutRows, 'POST', 'checkout', 1000)

// NFR15 还车交接：50 并发，P90 ≤ 1000ms。
const returnRows = prep.ids.map(id => [prep.admin, randomUUID(), 'admin/orders/' + id + '/return',
  JSON.stringify({ mileageKm: 12300 + Number(id), condition: '还车车况正常', photoIds: [] }), '-', '-'])
const back = measure('return', n, returnRows, 'POST', 'return', 1000)

// NFR16 结算：50 并发，P90 ≤ 1000ms。
const settleRows = prep.ids.map(id => [prep.admin, randomUUID(), 'admin/orders/' + id + '/settle', '{}', '-', '-'])
const settle = measure('settle', n, settleRows, 'POST', 'settle', 1000)

// NFR17 经营统计：50 并发，P90 ≤ 2000ms。
const startDate = day(-7), endDate = day(0)
const statsRows = prep.ids.map(() => [prep.admin, '-', 'admin/statistics?startDate=' + startDate + '&endDate=' + endDate, '{}', '-', '-'])
const stats = measure('statistics', n, statsRows, 'GET', 'statistics', 2000)

// NFR18 事件追溯：100 并发，P90 ≤ 500ms；订单不足时循环复用同一批订单。
const timelineIds = Array.from({ length: 100 }, (_, i) => prep.ids[i % prep.ids.length])
const timelineRows = timelineIds.map(id => [prep.driver, '-', 'orders/' + id + '/events', '{}', '-', '-'])
const timeline = measure('timeline', 100, timelineRows, 'GET', 'timeline', 500)

// 落库核对：全部结算、每单一笔收款、出/还车交接各一条、出车凭证已关联。
const final = sql(`SELECT
  (SELECT COUNT(*) FROM rental_order WHERE status='RENTING'),
  (SELECT COUNT(*) FROM rental_order WHERE status='RETURNED'),
  (SELECT COUNT(*) FROM rental_order WHERE status='SETTLED'),
  (SELECT COUNT(*) FROM settlement),
  (SELECT COUNT(*) FROM handover WHERE kind='OUT'),
  (SELECT COUNT(*) FROM handover WHERE kind='IN'),
  (SELECT COUNT(*) FROM handover_photo)`)
console.log('DB RENTING/RETURNED/SETTLED/settlement/OUT/IN/photos =', final)
const linked = sql(`SELECT COUNT(*),COUNT(DISTINCT file_id) FROM handover_photo
  WHERE file_id IN (${prep.photoIds.join(',')})`).split('\t').map(Number)
console.log('uploaded photo links =', linked)
assert.deepEqual(linked, [n, n], 'each uploaded handover photo must be linked exactly once')

const all = { checkout, back, settle, stats, timeline }
writeFileSync(join(output, 'summary.json'), JSON.stringify(all, null, 2))
for (const [name, rows] of Object.entries(all)) {
  for (const row of rows) {
    assert.equal(row.failed, 0, name + ' unexpected failures')
    assert.equal(row.success, row.n, name + ' not all succeeded')
  }
}
