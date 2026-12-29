import assert from 'node:assert/strict'
import { execFileSync, spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { closeSync, cpSync, mkdirSync, openSync, statSync } from 'node:fs'
import { resolve } from 'node:path'
import { setTimeout as pause } from 'node:timers/promises'
import { environment, out, save } from './measure.mjs'

const env = process.env
const source = 'driveflow_restore_source_a'
const destination = 'driveflow_restore_a'
const sourcePort = Number(env.RESTORE_SOURCE_PORT || 18189)
const restoredPort = Number(env.RESTORE_PORT || 18190)
const jar = resolve('server/target/driveflow.jar')
const folder = resolve(out)
const mysql = env.MYSQL || 'mysql'
const mysqlEnv = { ...env, MYSQL_PWD: env.DB_PASSWORD }
const args = ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(Number(env.DB_PORT)),
  '-u', env.DB_USER || 'driveflow', '--default-character-set=utf8mb4']
const photo = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=', 'base64')

assert.ok(env.DB_PASSWORD && env.JWT_SECRET && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD)
assert.ok(Number(env.DB_PORT) >= 1024 && sourcePort >= 1024 && restoredPort >= 1024 && sourcePort !== restoredPort)
const sql = (schema, input) => execFileSync(mysql, [...args, '-N', '-B', schema],
  { input, encoding:'utf8', env: mysqlEnv }).trim()
for (const schema of [source, destination]) {
  assert.equal(sql(schema, `SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${schema}'`), '0',
    `Create an empty isolated ${schema} before this run`)
}
mkdirSync(folder, { recursive: true })

async function response(port, path, token, body) {
  const headers = { ...(token && { Authorization: `Bearer ${token}` }) }
  const form = body instanceof FormData
  if (body) headers['Idempotency-Key'] = randomUUID()
  if (body && !form) headers['Content-Type'] = 'application/json'
  return fetch(`http://127.0.0.1:${port}/api/v1/${path}`, { headers, method: body ? 'POST' : 'GET',
    body: form ? body : body && JSON.stringify(body), redirect:'error', signal:AbortSignal.timeout(12000) })
}

async function api(port, path, token, body) {
  const res = await response(port, path, token, body)
  const result = await res.json()
  assert.ok(res.ok && result.code === 'OK', `${path}: ${res.status} ${result.code}`)
  return result.data
}

async function login(port, admin) {
  const username = admin ? 'admin' : 'driver'
  const password = admin ? env.DEMO_ADMIN_PASSWORD : env.DEMO_USER_PASSWORD
  return (await api(port, 'auth/login', null, { username, password })).accessToken
}

function start(schema, port, demo, fileDir) {
  const log = openSync(resolve(folder, `${schema}.log`), 'a')
  try {
    return spawn(env.JAVA || 'java', ['-Xmx768m', '-jar', jar], { windowsHide: true, stdio: ['ignore', log, log],
      env: { ...env, DB_HOST:'127.0.0.1', DB_NAME:schema, DEMO_ENABLED: String(demo),
        SERVER_ADDRESS:'127.0.0.1', SERVER_PORT:String(port), FILE_STORAGE_DIR:fileDir } })
  } finally { closeSync(log) }
}

async function stop(child) {
  if (child && child.exitCode === null && !child.signalCode) {
    const exited = once(child, 'exit')
    child.kill()
    await exited
  }
}

async function ready(child, port) {
  for (let i = 0; i < 120; i++) {
    assert.equal(child.exitCode, null, 'Application exited before health check')
    try {
      if ((await api(port, 'health')).status === 'UP') return
    } catch { /* A fresh lab may still be running Flyway or deploying BPMN. */ }
    await pause(1000)
  }
  throw Error(`Application on port ${port} did not become healthy`)
}

function day(offset) {
  return new Date(Date.now() + (8 + 24 * offset) * 3600000).toISOString().slice(0, 10)
}

async function book(token, vehicleId, offset) {
  const input = { vehicleId, startDate:day(offset), endDate:day(offset + 1) }
  const quote = await api(sourcePort, 'quotes', token, input)
  return api(sourcePort, 'orders', token, { ...input, quoteFingerprint: quote.quoteFingerprint })
}

function snapshot(schema, pendingId) {
  const tables = ['rental_order', 'order_event', 'handover', 'handover_photo', 'settlement', 'file_asset', 'notification']
  const rows = Object.fromEntries(tables.map(table => [table, sql(schema, `SELECT * FROM ${table} ORDER BY id`)]))
  const task = sql(schema, `SELECT t.ID_,t.PROC_INST_ID_,t.TASK_DEF_KEY_ FROM ACT_RU_TASK t
    JOIN rental_order o ON o.process_id=t.PROC_INST_ID_ WHERE o.id=${pendingId} AND o.status='PENDING'`)
  assert.equal(task.split('\t').at(-1), 'review')
  return { rows, task }
}

const sourceFiles = resolve(folder, 'source-files')
const backupFiles = resolve(folder, 'backup-files')
const restoredFiles = resolve(folder, 'restored-files')
const dump = resolve(folder, 'classroom.sql')
let child
try {
  child = start(source, sourcePort, true, sourceFiles)
  await ready(child, sourcePort)
  const user = await login(sourcePort, false)
  const admin = await login(sourcePort, true)
  const pending = await book(user, '101', 1)
  const settled = await book(user, '103', 0)
  await api(sourcePort, `admin/orders/${settled.id}/decision`, admin, { decision:'APPROVE' })
  const form = new FormData()
  form.set('scope', 'HANDOVER')
  form.set('file', new Blob([photo], { type: 'image/png' }), 'fixture.png')
  const file = await api(sourcePort, 'files', admin, form)
  await api(sourcePort, `admin/orders/${settled.id}/checkout`, admin, { mileageKm:100, condition:'fixture', photoIds:[file.id] })
  await api(sourcePort, `admin/orders/${settled.id}/return`, admin, { mileageKm:150, condition:'fixture', photoIds:[file.id] })
  const paid = await api(sourcePort, `admin/orders/${settled.id}/settle`, admin, {})
  assert.equal(paid.status, 'SETTLED')

  await stop(child)
  const before = snapshot(source, pending.id)
  execFileSync(env.MYSQLDUMP || 'mysqldump', [...args, '--single-transaction', '--no-tablespaces',
    '--set-gtid-purged=OFF', `--result-file=${dump}`, source], { env:mysqlEnv })
  cpSync(sourceFiles, backupFiles, { recursive:true, errorOnExist:true, force:false })

  const startImport = performance.now()
  const input = openSync(dump, 'r')
  try { execFileSync(mysql, [...args, '--binary-mode', destination], { stdio:[input, 'ignore', 'pipe'], env:mysqlEnv }) }
  finally { closeSync(input) }
  cpSync(backupFiles, restoredFiles, { recursive:true, errorOnExist:true, force:false })
  child = start(destination, restoredPort, false, restoredFiles)
  await ready(child, restoredPort)
  const restoredUser = await login(restoredPort, false)
  const restoredAdmin = await login(restoredPort, true)
  const task = await api(restoredPort, `admin/orders/${pending.id}/process`, restoredAdmin)
  assert.equal(task.currentNode, 'review')
  assert.equal(task.instanceId, before.task.split('\t')[1])
  const download = await response(restoredPort, `files/${file.id}`, restoredUser)
  assert.ok(download.ok && download.headers.get('content-type') === 'image/png')
  assert.deepEqual(Buffer.from(await download.arrayBuffer()), photo)
  const elapsedMs = Math.round(performance.now() - startImport)

  const after = snapshot(destination, pending.id)
  assert.deepEqual(after, before)
  assert.equal((await api(restoredPort, `orders/${pending.id}`, restoredUser)).status, 'PENDING')
  assert.deepEqual((await api(restoredPort, `orders/${settled.id}`, restoredUser)).settlement, paid.settlement)
  const counts = Object.fromEntries(Object.entries(after.rows).map(([table, content]) => [table, content.split('\n').length]))
  save('nfr43', { ...environment(), elapsedMs, limitMs:1800000, counts, tasks:1, photos:1,
    missing:0, photoBytes:photo.length, dumpBytes:statSync(dump).size, pass:elapsedMs <= 1800000 })
  assert.ok(elapsedMs <= 1800000)
  console.log(`NFR43: ${elapsedMs} ms, 2 orders, 1 original Flowable task, 1 payment, 1 matching photo, zero missing records`)
} finally {
  await stop(child)
}
