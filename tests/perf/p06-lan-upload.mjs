// P06 固定局域网独立客户端复测：不访问数据库，不依赖项目账号数据，只通过 HTTP 访问后端。
// 在另一台设备上运行：
//   $env:P06_BASE_URL='http://<后端局域网IP>:18239'
//   $env:DEMO_ADMIN_PASSWORD='<演示管理员口令>'
//   node tests/perf/p06-lan-upload.mjs
// 默认单管理员依次上传 30 个 5 MiB 文件（PNG/JPEG 交替，15 张车图 + 15 张交接凭证），
// 车图匿名回读、交接凭证由上传管理员回读；逐文件核对 MIME、字节数和 SHA-256。
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { mkdirSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import { resolve } from 'node:path'
import { jpegAtSize, pngAtSize, P06_BYTES } from './c-fixtures.mjs'

const env = process.env
const baseUrl = String(env.P06_BASE_URL || '').replace(/\/$/, '')
assert.match(baseUrl, /^https?:\/\/[^/]+$/, 'Set P06_BASE_URL, e.g. http://192.168.1.20:18239')
const api = baseUrl + '/api/v1'
const adminUsername = env.P06_ADMIN_USERNAME || 'admin'
const count = Number(env.P06_FILES || 30)
const limitMs = Number(env.P06_P90_MS || 3000)
assert.ok(Number.isInteger(count) && count >= 2 && count % 2 === 0, 'P06_FILES must be an even number >= 2')
assert.ok(env.DEMO_ADMIN_PASSWORD, 'Set DEMO_ADMIN_PASSWORD to the demo headquarters administrator password')

const sha256 = bytes => createHash('sha256').update(bytes).digest('hex')
const round = (value, digits = 2) => Number(value.toFixed(digits))
const percentile = (sorted, p) => sorted.length ? sorted[Math.ceil(p * sorted.length) - 1] : null
const stamp = new Date().toISOString().replaceAll(':', '').replaceAll('.', '').replaceAll('-', '')
const output = resolve(env.P06_OUT || 'server/target/perf-c', 'p06-lan-' + stamp)
mkdirSync(output, { recursive: true })

const addresses = Object.entries(os.networkInterfaces()).flatMap(([name, items]) =>
  (items || []).filter(item => item.family === 'IPv4' && !item.internal).map(item => ({ name, address: item.address })))
const startedAt = new Date().toISOString()

async function login() {
  const response = await fetch(api + '/auth/login', {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ username: adminUsername, password: env.DEMO_ADMIN_PASSWORD }),
    redirect: 'error', signal: AbortSignal.timeout(15000)
  })
  const payload = await response.json()
  assert.equal(response.status, 200, 'login HTTP ' + response.status)
  assert.equal(payload.code, 'OK', 'login ' + payload.code)
  assert.equal(payload.data.user.role, 'ADMIN', 'P06 LAN client must login as an administrator')
  return payload.data.accessToken
}

const token = await login()
const png = pngAtSize()
const jpeg = jpegAtSize()
assert.equal(png.length, P06_BYTES)
assert.equal(jpeg.length, P06_BYTES)
const uploads = []
const readbacks = []

for (let index = 0; index < count; index++) {
  const format = index % 2 === 0 ? 'PNG' : 'JPEG'
  const scope = index < count / 2 ? 'VEHICLE' : 'HANDOVER'
  const mime = format === 'PNG' ? 'image/png' : 'image/jpeg'
  const extension = format === 'PNG' ? 'png' : 'jpg'
  const bytes = format === 'PNG' ? png : jpeg
  const digest = sha256(bytes)
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', new Blob([bytes], { type: mime }), `p06-lan-${String(index + 1).padStart(2, '0')}.${extension}`)
  const uploadStarted = performance.now()
  let uploadResponse, uploadPayload, uploadError
  try {
    uploadResponse = await fetch(api + '/files', {
      method: 'POST', headers: { Authorization: 'Bearer ' + token, Accept: 'application/json' },
      body: form, redirect: 'error', signal: AbortSignal.timeout(30000)
    })
    try { uploadPayload = await uploadResponse.json() } catch { uploadPayload = null }
  } catch (error) {
    uploadError = error?.name === 'TimeoutError' ? 'timeout' : String(error?.cause?.code || error?.message || error)
  }
  const uploadMs = performance.now() - uploadStarted
  const id = uploadPayload?.data?.id
  const uploadOk = !uploadError && uploadResponse?.status === 201 && uploadPayload?.code === 'OK' && /^[1-9]\d*$/.test(String(id))
  const upload = {
    index: index + 1, scope, format, mime, bytes: bytes.length, sha256: digest,
    ms: round(uploadMs), status: uploadResponse?.status ?? 0, code: uploadPayload?.code ?? null,
    id: uploadOk ? String(id) : null, ok: uploadOk, technical: Boolean(uploadError) || (uploadResponse?.status ?? 0) >= 500,
    error: uploadError || (uploadOk ? null : `HTTP_${uploadResponse?.status}_${uploadPayload?.code || 'INVALID'}`)
  }
  uploads.push(upload)
  if (!uploadOk) continue
  const readStarted = performance.now()
  let readResponse, readError
  let readBytes = null
  try {
    readResponse = await fetch(api + '/files/' + id, {
      headers: scope === 'HANDOVER' ? { Authorization: 'Bearer ' + token } : {},
      redirect: 'error', signal: AbortSignal.timeout(15000)
    })
    readBytes = Buffer.from(await readResponse.arrayBuffer())
  } catch (error) {
    readError = error?.name === 'TimeoutError' ? 'timeout' : String(error?.cause?.code || error?.message || error)
  }
  const readMs = performance.now() - readStarted
  const readHash = readBytes ? sha256(readBytes) : null
  const readOk = !readError && readResponse?.status === 200 && readHash === digest
    && (readResponse.headers.get('content-type') || '').startsWith(mime)
  readbacks.push({ index: index + 1, scope, id: String(id), ms: round(readMs), status: readResponse?.status ?? 0,
    mime: readResponse?.headers.get('content-type') || null, bytes: readBytes?.length ?? null,
    sha256: readHash, expectedSha256: digest, ok: readOk, error: readError || (readOk ? null : 'READBACK_MISMATCH') })
}

const uploadTimes = uploads.filter(row => row.ok).map(row => row.ms).sort((a, b) => a - b)
const readTimes = readbacks.filter(row => row.ok).map(row => row.ms).sort((a, b) => a - b)
const uploadTotalMs = uploadTimes.reduce((sum, value) => sum + value, 0)
const readTotalMs = readTimes.reduce((sum, value) => sum + value, 0)
const uploadP90 = percentile(uploadTimes, 0.9)
const readP90 = percentile(readTimes, 0.9)
const technical = uploads.filter(row => row.technical).length + readbacks.filter(row => !row.ok && row.error === 'timeout').length
const failedUploads = uploads.filter(row => !row.ok).length
const failedReadbacks = readbacks.filter(row => !row.ok).length
const requiredReadbacks = uploads.filter(row => row.ok).length
const passed = failedUploads === 0 && failedReadbacks === 0 && readbacks.length === requiredReadbacks
  && technical / count < 0.01 && uploadP90 !== null && uploadP90 <= limitMs
const summary = {
  requirement: 'NFR25 / P06（固定局域网独立客户端）',
  fixedLanIndependentClient: true,
  startedAt, finishedAt: new Date().toISOString(),
  client: { hostname: os.hostname(), addresses, node: process.version },
  serverBaseUrl: baseUrl, adminUsername, files: count, bytesPerFile: P06_BYTES,
  generated: { pngSha256: sha256(png), jpegSha256: sha256(jpeg) },
  linkBandwidthMbps: env.P06_LINK_BANDWIDTH_MBPS ? Number(env.P06_LINK_BANDWIDTH_MBPS) : null,
  note: env.P06_LINK_BANDWIDTH_MBPS ? null : '请在另一端记录固定局域网链路带宽/协商速率后填入 linkBandwidthMbps',
  upload: { total: uploads.length, success: uploadTimes.length, failed: failedUploads,
    technicalErrors: uploads.filter(row => row.technical).length,
    meanMs: uploadTimes.length ? round(uploadTotalMs / uploadTimes.length) : null,
    p90Ms: uploadP90, maxMs: uploadTimes.length ? round(uploadTimes.at(-1)) : null, limitMs,
    achievedMbps: uploadTotalMs ? round((uploadTimes.length * P06_BYTES * 8) / (uploadTotalMs / 1000) / 1_000_000) : null },
  readback: { total: readbacks.length, success: readTimes.length, failed: failedReadbacks,
    meanMs: readTimes.length ? round(readTotalMs / readTimes.length) : null,
    p90Ms: readP90, maxMs: readTimes.length ? round(readTimes.at(-1)) : null,
    allBytesAndSha256Match: failedReadbacks === 0 && readbacks.length === requiredReadbacks },
  passed, uploads, readbacks
}
writeFileSync(resolve(output, 'p06-lan-upload-summary.json'), JSON.stringify(summary, null, 2) + '\n')
console.log(JSON.stringify({ ...summary, uploads: undefined, readbacks: undefined }, null, 2))
console.log('output', output)
if (!passed) process.exitCode = 1
