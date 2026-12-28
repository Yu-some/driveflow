import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import os from 'node:os'
import { performance } from 'node:perf_hooks'
import {
  apiBase, assertPerfDatabase, dbName, env, loginCredentials, outputDirectory, percentile, round, sha256,
  sql, userPrefix, validatePrefix, writeJson,
} from './c-common.mjs'
import { makeP06Fixtures, P06_BYTES } from './c-fixtures.mjs'

/**
 * NFR25 / P06：单管理员依次上传 30 个 5 MiB 有效文件（JPEG/PNG 与车图/交接各半）。
 * 上传、公开车图回读（B 的消费路径）、交接所属用户回读（D 的消费路径）分别计时与核对。
 */
assertPerfDatabase()
validatePrefix()
const { userPassword, adminUsername, adminPassword } = loginCredentials()
const count = Number(env.PERF_UPLOAD_FILES || 30)
const p90LimitMs = Number(env.PERF_UPLOAD_P90_MS || 3000)
assert.ok(Number.isInteger(count) && count >= 2 && count % 2 === 0, 'PERF_UPLOAD_FILES 须为不小于 2 的偶数')
const startedAt = new Date().toISOString()
const accountPattern = `^${userPrefix}[0-9]+$`
const readbackAccounts = sql(`SELECT username FROM user_account
  WHERE username REGEXP '${accountPattern}' AND role='USER' AND status='ACTIVE'
  ORDER BY CHAR_LENGTH(username),username,id`)
  .split('\n').filter(Boolean)
const ownerUsername = env.PERF_READBACK_USER || readbackAccounts[0]
const otherUsername = env.PERF_OTHER_USER || readbackAccounts.find(username => username !== ownerUsername)
assert.ok(ownerUsername && otherUsername, '需要至少两个符合前缀的有效普通账号用于归属回读')

async function loginChecked(username, password) {
  const started = performance.now()
  const response = await fetch(apiBase + '/auth/login', {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ username, password }), redirect: 'error', signal: AbortSignal.timeout(10_000),
  })
  const payload = await response.json()
  assert.equal(response.status, 200, '登录失败 HTTP ' + response.status)
  assert.equal(payload.code, 'OK', '登录失败 ' + payload.code)
  assert.ok(payload.data.accessToken)
  return { token: payload.data.accessToken, user: payload.data.user, ms: performance.now() - started }
}

const admin = await loginChecked(adminUsername, adminPassword)
assert.equal(admin.user.role, 'ADMIN', '上传账号必须是管理员')
const owner = await loginChecked(ownerUsername, userPassword)
assert.equal(owner.user.role, 'USER', '交接凭证回读账号必须是普通用户')
const other = await loginChecked(otherUsername, userPassword)
const adminId = Number(admin.user.id)

const output = outputDirectory('c-upload')
const fixtures = makeP06Fixtures()
assert.equal(fixtures.size, P06_BYTES)
const png = readFileSync(fixtures.png.path)
const jpeg = readFileSync(fixtures.jpeg.path)
assert.equal(png.length, P06_BYTES)
assert.equal(jpeg.length, P06_BYTES)
assert.equal(sha256(png), fixtures.png.sha256)
assert.equal(sha256(jpeg), fixtures.jpeg.sha256)
console.log(`[P06] fixtures: ${P06_BYTES} bytes PNG=${fixtures.png.sha256.slice(0, 12)} JPEG=${fixtures.jpeg.sha256.slice(0, 12)}`)

const uploads = []
for (let index = 0; index < count; index++) {
  const format = index % 2 === 0 ? 'PNG' : 'JPEG'
  const scope = index < count / 2 ? 'VEHICLE' : 'HANDOVER'
  const bytes = format === 'PNG' ? png : jpeg
  const mime = format === 'PNG' ? 'image/png' : 'image/jpeg'
  const extension = format === 'PNG' ? 'png' : 'jpg'
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', new Blob([bytes], { type: mime }), `p06-${String(index + 1).padStart(2, '0')}.${extension}`)
  const started = performance.now()
  let response, payload, error
  try {
    response = await fetch(apiBase + '/files', {
      method: 'POST', headers: { Authorization: 'Bearer ' + admin.token, Accept: 'application/json' },
      body: form, redirect: 'error', signal: AbortSignal.timeout(30_000),
    })
    const text = await response.text()
    try { payload = JSON.parse(text) } catch { payload = null }
  } catch (caught) {
    error = caught?.name === 'TimeoutError' ? 'timeout' : String(caught?.cause?.code || caught?.message || caught)
  }
  const ms = performance.now() - started
  const id = payload?.data?.id
  const ok = !error && response.status === 201 && payload?.code === 'OK' && /^[1-9]\d*$/.test(String(id))
  const technical = Boolean(error) || (response && response.status >= 500)
  const record = {
    index: index + 1, scope, format, mime, bytes: bytes.length, sha256: sha256(bytes),
    ms: round(ms, 2), status: response?.status ?? 0, code: payload?.code ?? null, id: ok ? String(id) : null,
    ok, technical, error: error || (ok ? null : 'HTTP_' + response?.status + '_' + (payload?.code || 'INVALID')),
  }
  uploads.push(record)
  if (!ok) console.log(`[P06] upload ${index + 1} failed: ${record.error}`)
}

const uploadTimes = uploads.filter(item => item.ok).map(item => item.ms).sort((a, b) => a - b)
const technicalErrors = uploads.filter(item => item.technical).length
const unexpectedUploads = uploads.filter(item => !item.ok && !item.technical).length
const uploadTechnicalErrorRate = round(100 * technicalErrors / uploads.length, 4)
const uploadP90 = percentile(uploadTimes, 0.9)
const uploadSummary = {
  total: uploads.length, success: uploadTimes.length,
  technicalErrors, unexpectedErrors: unexpectedUploads,
  technicalErrorRatePercent: uploadTechnicalErrorRate,
  meanMs: uploadTimes.length ? round(uploadTimes.reduce((a, b) => a + b, 0) / uploadTimes.length) : null,
  p90Ms: uploadP90, p99Ms: percentile(uploadTimes, 0.99), maxMs: uploadTimes.length ? round(uploadTimes.at(-1)) : null,
  p90LimitMs, passed: uploadTimes.length === uploads.length && uploadTechnicalErrorRate < 1
    && unexpectedUploads === 0 && uploadP90 !== null && uploadP90 <= p90LimitMs,
}

// 用数据库行核对文件编号、用途、MIME 和精确大小；不读取或保存随机存储名以外的服务器路径。
const vehicleUploads = uploads.filter(item => item.ok && item.scope === 'VEHICLE')
const handoverUploads = uploads.filter(item => item.ok && item.scope === 'HANDOVER')
assert.ok(vehicleUploads.length > 0 && handoverUploads.length > 0, '两种用途都需要成功上传样本')
const allIds = uploads.filter(item => item.ok).map(item => Number(item.id))
const dbRows = sql(`SELECT id,uploader_id,mime_type,byte_size,scope FROM file_asset
  WHERE id IN (${allIds.join(',')}) ORDER BY id`).split('\n').filter(Boolean).map(line => {
  const [id, uploader, mime, bytes, scope] = line.split('\t')
  return { id: Number(id), uploaderId: Number(uploader), mimeType: mime, byteSize: Number(bytes), scope }
})
const dbMismatches = uploads.filter(item => item.ok).filter(item => {
  const row = dbRows.find(value => value.id === Number(item.id))
  return !row || row.scope !== item.scope || row.mimeType !== item.mime || row.byteSize !== P06_BYTES
    || row.uploaderId !== adminId
})
assert.equal(dbRows.length, uploads.filter(item => item.ok).length, 'file_asset 行数与成功上传数不一致')
assert.equal(dbMismatches.length, 0, 'file_asset 核对不一致')

// 为交接照片创建一条真实所属关系：P06 临时订单 -> OUT 交接单 -> handover_photo。
// 只用于验证按所属用户回读的权限路径，不是 D 的正式交接/结算界面验收。
const vehicleId = sql("SELECT id FROM vehicle WHERE status='LISTED' ORDER BY id LIMIT 1")
const pricingId = sql('SELECT id FROM pricing_version ORDER BY version_no DESC,id DESC LIMIT 1')
assert.match(vehicleId, /^[1-9]\d*$/)
assert.match(pricingId, /^[1-9]\d*$/)
const orderNo = 'P06-' + Date.now().toString(36) + '-' + randomUUID().slice(0, 8)
const quoteJson = JSON.stringify({
  ruleVersion: '1', quoteFingerprint: 'p06-local-fixture',
  dailyAmounts: Array(7).fill('300.00'), subtotal: '2220.00', discount: '222.00', total: '1998.00',
  dailyPrice: '300.00', minDays: 7, rate: '0.90',
}).replaceAll("'", "''")
const vehicleJson = JSON.stringify({ id: Number(vehicleId), model: 'P06性能样例', dailyPrice: 300 }).replaceAll("'", "''")
sql(`INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
  vehicle_snapshot,quote_snapshot,rent_amount)
  VALUES ('${orderNo}',${Number(owner.user.id)},${vehicleId},${pricingId},
  DATE_ADD(CURDATE(),INTERVAL 10 DAY),DATE_ADD(CURDATE(),INTERVAL 17 DAY),'APPROVED',
  '${vehicleJson}','${quoteJson}',1998.00)`)
const orderId = sql(`SELECT id FROM rental_order WHERE order_no='${orderNo}'`)
assert.match(orderId, /^[1-9]\d*$/)
sql(`INSERT INTO handover(order_id,kind,operator_id,occurred_at,mileage_km,condition_note,model_snapshot)
  VALUES (${orderId},'OUT',${adminId},CURRENT_TIMESTAMP(3),1200,'P06 本地性能测试用虚构交接记录','P06性能样例')`)
const handoverId = sql(`SELECT id FROM handover WHERE order_id=${orderId} AND kind='OUT'`)
assert.match(handoverId, /^[1-9]\d*$/)
sql(`INSERT INTO handover_photo(handover_id,file_id) VALUES `
  + handoverUploads.map(item => `(${handoverId},${Number(item.id)})`).join(','))

async function readBack(path, token) {
  const started = performance.now()
  const headers = { Accept: '*/*' }
  if (token) headers.Authorization = 'Bearer ' + token
  try {
    const response = await fetch(apiBase + path, {
      headers, redirect: 'error', signal: AbortSignal.timeout(20_000),
    })
    const body = Buffer.from(await response.arrayBuffer())
    const ms = performance.now() - started
    return { ms, status: response.status, mime: response.headers.get('content-type'), body }
  } catch (error) {
    return { ms: performance.now() - started, status: 0, mime: null, error: String(error?.message || error) }
  }
}

function verifyReadback(items, reads) {
  const rows = items.map((item, index) => {
    const read = reads[index]
    const expectedMime = item.mime
    const ok = read.status === 200 && String(read.mime || '').split(';')[0] === expectedMime
      && read.body?.length === P06_BYTES && sha256(read.body) === item.sha256
    return {
      id: Number(item.id), format: item.format, ms: round(read.ms, 2), status: read.status,
      bytes: read.body?.length ?? null, sha256Matched: Boolean(read.body && sha256(read.body) === item.sha256),
      ok, error: read.error || (ok ? null : 'READBACK_MISMATCH'),
    }
  })
  const times = rows.filter(row => row.ok).map(row => row.ms).sort((a, b) => a - b)
  return {
    rows,
    summary: {
      total: rows.length, verified: rows.filter(row => row.ok).length,
      meanMs: times.length ? round(times.reduce((a, b) => a + b, 0) / times.length) : null,
      p90Ms: percentile(times, 0.9), maxMs: times.length ? round(times.at(-1)) : null,
      passed: rows.every(row => row.ok),
    },
  }
}

console.log(`[P06] uploading complete: ${uploadTimes.length}/${count}, p90=${uploadP90}ms; reading back ${vehicleUploads.length} vehicle images as public + ${handoverUploads.length} handover photos as order owner`)
const vehicleReads = []
for (const item of vehicleUploads) vehicleReads.push(await readBack('/files/' + item.id))
const vehicleReadback = verifyReadback(vehicleUploads, vehicleReads)

const handoverReads = []
for (const item of handoverUploads) handoverReads.push(await readBack('/files/' + item.id, owner.token))
const handoverReadback = verifyReadback(handoverUploads, handoverReads)

// NFR07 运行时抽查：匿名不可读交接照，非所属用户返回不存在，所属用户可读。
const firstHandover = handoverUploads[0].id
const anonymous = await readBack('/files/' + firstHandover)
const stranger = await readBack('/files/' + firstHandover, other.token)
const accessControl = {
  anonymousStatus: anonymous.status,
  anonymousExpected: 401,
  nonOwnerStatus: stranger.status,
  nonOwnerExpected: 404,
  passed: anonymous.status === 401 && stranger.status === 404,
}

const summary = {
  requirement: 'NFR25 / P06（含 NFR07 回读抽查）',
  apiBase, database: dbName,
  startedAt,
  endedAt: new Date().toISOString(),
  network: {
    note: env.PERF_LINK_NOTE || '客户端与服务端同机，目标为回环地址；不是独立局域网客户端。最终验收需在固定局域网复跑。',
    apiHost: env.PERF_HOST || '127.0.0.1',
    hostname: os.hostname(),
    localAddresses: Object.values(os.networkInterfaces()).flat()
      .filter(item => item && item.family === 'IPv4' && !item.internal).map(item => item.address),
  },
  fixtures: { bytesPerFile: P06_BYTES, pngSha256: fixtures.png.sha256, jpegSha256: fixtures.jpeg.sha256 },
  files: uploads, upload: uploadSummary,
  databaseCheck: { rows: dbRows.length, mismatches: dbMismatches },
  ownershipFixture: { kind: 'local performance fixture only', orderNo, orderId: Number(orderId), handoverId: Number(handoverId), ownerUsername },
  accessControl,
  readback: {
    vehicle: { path: 'anonymous GET /files/{id}', ...vehicleReadback },
    handover: { path: 'order-owner GET /files/{id} via handover_photo -> handover -> rental_order', ...handoverReadback },
  },
  passed: uploadSummary.passed && accessControl.passed && vehicleReadback.summary.passed && handoverReadback.summary.passed,
}
writeJson(output, 'upload-summary.json', summary)
console.table([uploadSummary, { ...vehicleReadback.summary, kind: 'vehicleReadback' }, { ...handoverReadback.summary, kind: 'handoverReadback' }])
console.log(`[P06] overall ${summary.passed ? 'PASS' : 'FAIL'} -> ${output}`)
assert.ok(summary.passed, 'P06 上传/回读核对未通过，请查看逐次报告')
