import assert from 'node:assert/strict'
import dgram from 'node:dgram'
import { lookup } from 'node:dns/promises'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { isIP } from 'node:net'
import os from 'node:os'
import { join, resolve } from 'node:path'
import { performance } from 'node:perf_hooks'
import {
  apiBase, env, outputDirectory, percentile, perfPort, round, sha256, writeJson,
} from './c-common.mjs'
import { makeP06Fixtures, P06_BYTES } from './c-fixtures.mjs'

/**
 * NFR25 / P06：电脑 B 只通过 HTTP 调用电脑 A 的隔离服务，依次上传 30 个 5 MiB 有效文件
 * （JPEG/PNG 与车图/交接各半），再分别回读公开车图与总部管理员可读的交接照片。
 * 不访问 MySQL；上传、车图回读、交接照片回读分别计时与核对。
 */
const host = String(env.PERF_HOST || '').trim()
const formal = env.P06_FORMAL !== 'false'
assert.ok(host, '正式 P06 必须把 PERF_HOST 设为电脑 A 的局域网 IPv4 地址')
if (formal) {
  assert.equal(isIP(host), 4, '正式 P06 的 PERF_HOST 必须是电脑 A 的 IPv4 局域网地址')
  const octets = host.split('.').map(Number)
  const privateIpv4 = octets[0] === 10
    || (octets[0] === 172 && octets[1] >= 16 && octets[1] <= 31)
    || (octets[0] === 192 && octets[1] === 168)
  assert.ok(privateIpv4, '正式 P06 的 PERF_HOST 必须是局域网私有 IPv4，不能是回环、VPN 或公网地址')
}

const resolved = await lookup(host, { all: true, verbatim: true }).catch(() => [])
assert.ok(resolved.length > 0, '无法解析 PERF_HOST: ' + host)
const targetAddresses = [...new Set(resolved.map(item => item.address))]
const target = resolved.find(item => item.family === 4) || resolved[0]
const localAddresses = Object.entries(os.networkInterfaces()).flatMap(([interfaceName, rows]) =>
  (rows || []).filter(item => item && item.family === 'IPv4' && !item.internal)
    .map(item => ({ ...item, interfaceName })))
const localAddressSet = new Set(localAddresses.map(item => item.address))
const loopbackTarget = targetAddresses.some(address => address === '::1'
  || address.startsWith('127.') || address === '::ffff:127.0.0.1')
const sameHostTarget = targetAddresses.some(address => localAddressSet.has(address))
function ipv4ToInt(address) {
  return address.split('.').reduce((value, part) => ((value << 8) | Number(part)) >>> 0, 0)
}
const sameSubnetTarget = target.family === 4 && localAddresses.some(local => local.netmask
  && ((ipv4ToInt(target.address) & ipv4ToInt(local.netmask)) >>> 0)
    === ((ipv4ToInt(local.address) & ipv4ToInt(local.netmask)) >>> 0))
if (formal) {
  assert.ok(!loopbackTarget, '正式 P06 不能访问 127.0.0.1 或 localhost')
  assert.ok(!sameHostTarget, '正式 P06 的目标地址属于电脑 B 本机；必须指向独立电脑 A')
  assert.ok(sameSubnetTarget, '正式 P06 的目标地址未与电脑 B 的任何实际 IPv4 网卡处于同一网段')
}

const adminUsername = env.PERF_ADMIN_USERNAME || 'admin'
const adminPassword = env.PERF_ADMIN_PASSWORD || env.DEMO_ADMIN_PASSWORD
assert.ok(adminPassword, '请设置电脑 A 上的虚构管理员口令 DEMO_ADMIN_PASSWORD 或 PERF_ADMIN_PASSWORD')
const count = Number(env.PERF_UPLOAD_FILES || 30)
const p90LimitMs = Number(env.PERF_UPLOAD_P90_MS || 3000)
assert.ok(Number.isInteger(count) && count >= 2 && count % 2 === 0, 'PERF_UPLOAD_FILES 须为不小于 2 的偶数')

// 这些字段只记录操作者从两端真实网卡/网络设置中读到的信息；脚本无法替操作者确认物理双机条件。
const link = {
  adapter: env.PERF_ADAPTER || null,
  type: env.PERF_LINK_TYPE || null,
  speedMbps: env.PERF_LINK_SPEED_MBPS === undefined ? null : Number(env.PERF_LINK_SPEED_MBPS),
  note: env.PERF_LINK_NOTE || null,
}
if (formal) {
  assert.ok(link.adapter, '正式 P06 需设置 PERF_ADAPTER（电脑 B 实际使用的网卡名称）')
  assert.ok(link.type, '正式 P06 需设置 PERF_LINK_TYPE（有线或无线的真实连接方式）')
  assert.ok(Number.isFinite(link.speedMbps) && link.speedMbps > 0,
    '正式 P06 需设置 PERF_LINK_SPEED_MBPS（电脑 B 实际网卡协商带宽，Wi-Fi 也按实测填写）')
  assert.ok(link.note, '正式 P06 需设置 PERF_LINK_NOTE（B 端网络概况，并注明 A/B 同局域网、关闭 VPN/代理/AP 隔离）')
}

/** 通过一次 UDP connect 查本机到目标的出口地址，不发送业务数据；失败时返回空并保留全部本地地址供人工核对。 */
function findEgress(destination, port) {
  return new Promise(resolveEgress => {
    const socket = dgram.createSocket(destination.family === 6 ? 'udp6' : 'udp4')
    let settled = false
    const finish = value => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      try { socket.close() } catch { /* already closed */ }
      resolveEgress(value)
    }
    const timer = setTimeout(() => finish(null), 1500)
    socket.once('error', () => finish(null))
    socket.connect(port, destination.address, () => {
      const address = socket.address().address.replace(/^::ffff:/, '')
      const iface = Object.entries(os.networkInterfaces()).find(([, rows]) =>
        (rows || []).some(item => item && item.address === address))
      finish({ sourceAddress: address, interfaceName: iface?.[0] || null })
    })
  })
}

const egress = await findEgress(target, perfPort)
const startedAt = new Date().toISOString()
console.log(`[P06] role=computer-B target=${host}:${perfPort} formal=${formal} hostname=${os.hostname()}`)

async function loginChecked(username, password) {
  const started = performance.now()
  const response = await fetch(apiBase + '/auth/login', {
    method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ username, password }), redirect: 'error', signal: AbortSignal.timeout(10_000),
  })
  const text = await response.text()
  let payload = null
  try { payload = JSON.parse(text) } catch { /* asserted below */ }
  assert.equal(response.status, 200, '登录失败 HTTP ' + response.status)
  assert.equal(payload?.code, 'OK', '登录失败 ' + (payload?.code || 'INVALID_RESPONSE'))
  assert.ok(payload.data?.accessToken, '登录响应缺少 accessToken')
  return { token: payload.data.accessToken, user: payload.data.user, ms: performance.now() - started }
}

const admin = await loginChecked(adminUsername, adminPassword)
assert.equal(admin.user.role, 'ADMIN', '上传与交接照片回读账号必须是总部管理员')
assert.ok(admin.user.storeId == null, '上传与交接照片回读账号必须是总部管理员（storeId 为空）')

const output = outputDirectory('c-upload')
const readbackDirectory = resolve(output, 'readback')
mkdirSync(readbackDirectory, { recursive: true })
const fixtures = makeP06Fixtures()
assert.equal(fixtures.size, P06_BYTES)
const png = readFileSync(fixtures.png.path)
const jpeg = readFileSync(fixtures.jpeg.path)
assert.equal(png.length, P06_BYTES)
assert.equal(jpeg.length, P06_BYTES)
assert.equal(sha256(png), fixtures.png.sha256)
assert.equal(sha256(jpeg), fixtures.jpeg.sha256)
console.log(`[P06] fixtures: ${P06_BYTES} bytes PNG=${fixtures.png.sha256.slice(0, 12)} JPEG=${fixtures.jpeg.sha256.slice(0, 12)}`)

// 画面上传器只接收管理员上传的车图和交接凭证；每个文件顺序发送并计时到响应体读完。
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
const totalUploadMs = uploads.reduce((sum, item) => sum + item.ms, 0)
const uploadSummary = {
  total: uploads.length, success: uploadTimes.length,
  technicalErrors, unexpectedErrors: unexpectedUploads,
  technicalErrorRatePercent: uploadTechnicalErrorRate,
  meanMs: uploadTimes.length ? round(uploadTimes.reduce((a, b) => a + b, 0) / uploadTimes.length) : null,
  p90Ms: uploadP90, p99Ms: percentile(uploadTimes, 0.99), maxMs: uploadTimes.length ? round(uploadTimes.at(-1)) : null,
  totalBytes: uploadTimes.length * P06_BYTES,
  effectiveMiBPerSecond: totalUploadMs > 0
    ? round((uploadTimes.length * P06_BYTES / 1024 / 1024) / (totalUploadMs / 1000), 2) : null,
  p90LimitMs, passed: uploadTimes.length === uploads.length && uploadTechnicalErrorRate < 1
    && unexpectedUploads === 0 && uploadP90 !== null && uploadP90 <= p90LimitMs,
}

const vehicleUploads = uploads.filter(item => item.ok && item.scope === 'VEHICLE')
const handoverUploads = uploads.filter(item => item.ok && item.scope === 'HANDOVER')
assert.ok(vehicleUploads.length > 0 && handoverUploads.length > 0, '两种用途都需要成功上传样本')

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

function verifyReadback(items, reads, name) {
  const rows = items.map((item, index) => {
    const read = reads[index]
    const expectedMime = item.mime
    const ok = read.status === 200 && String(read.mime || '').split(';')[0] === expectedMime
      && read.body?.length === P06_BYTES && sha256(read.body) === item.sha256
    let savedAs = null
    if (read.status === 200 && read.body?.length) {
      savedAs = `readback/${name}-${String(index + 1).padStart(2, '0')}-file-${item.id}.${item.format === 'PNG' ? 'png' : 'jpg'}`
      writeFileSync(join(output, savedAs), read.body)
    }
    return {
      id: Number(item.id), format: item.format, ms: round(read.ms, 2), status: read.status,
      bytes: read.body?.length ?? null, sha256Matched: Boolean(read.body && sha256(read.body) === item.sha256),
      savedAs, ok, error: read.error || (ok ? null : 'READBACK_MISMATCH'),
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

console.log(`[P06] uploading complete: ${uploadTimes.length}/${count}, p90=${uploadP90}ms; reading back ${vehicleUploads.length} vehicle images as public + ${handoverUploads.length} handover photos as headquarters admin`)
const vehicleReads = []
for (const item of vehicleUploads) vehicleReads.push(await readBack('/files/' + item.id))
const vehicleReadback = verifyReadback(vehicleUploads, vehicleReads, 'vehicle')

const handoverReads = []
for (const item of handoverUploads) handoverReads.push(await readBack('/files/' + item.id, admin.token))
const handoverReadback = verifyReadback(handoverUploads, handoverReads, 'handover')

// 运行时抽查：匿名不可读交接照，电脑 B 用总部管理员令牌按授权回读。
const firstHandover = handoverUploads[0].id
const anonymous = await readBack('/files/' + firstHandover)
const accessControl = {
  anonymousStatus: anonymous.status,
  anonymousExpected: 401,
  passed: anonymous.status === 401,
}

const summary = {
  requirement: 'NFR25 / P06 图片上传与回读',
  clientRole: 'computer B / independent client',
  apiBase,
  databaseAccess: 'none（电脑 B 仅调用 HTTP API，不连接 MySQL）',
  startedAt,
  endedAt: new Date().toISOString(),
  network: {
    note: link.note || '未填写连接说明；仅供脚本自检，不得作为正式 P06 证据。',
    apiHost: target.address,
    targetHost: host,
    targetAddresses,
    port: perfPort,
    loopbackTarget,
    sameHostTarget,
    sameSubnetTarget,
    hostname: os.hostname(),
    platform: `${os.type()} ${os.release()}`,
    node: process.version,
    localAddresses: localAddresses.map(item => ({
      interface: item.interfaceName, address: item.address, netmask: item.netmask,
    })),
    egressSourceAddress: egress?.sourceAddress ?? null,
    egressInterface: egress?.interfaceName ?? null,
    adapter: link.adapter,
    linkType: link.type,
    linkSpeedMbps: Number.isFinite(link.speedMbps) ? link.speedMbps : null,
  },
  acceptance: {
    formalP06: formal,
    operatorDeclaredFormal: formal,
    note: formal
      ? '目标为局域网私有 IPv4 且不属于电脑 B；仍需人工作出双机/固定局域网/防火墙确认，脚本不能替代。'
      : 'P06_FORMAL=false 的脚本自检，不能作为正式 P06 验收证据。',
  },
  fixtures: { bytesPerFile: P06_BYTES, pngSha256: fixtures.png.sha256, jpegSha256: fixtures.jpeg.sha256 },
  files: uploads, upload: uploadSummary,
  accessControl,
  readback: {
    vehicle: { path: 'anonymous GET /files/{id}', ...vehicleReadback },
    handover: { path: 'headquarters-admin GET /files/{id}', ...handoverReadback },
  },
  passed: uploadSummary.passed && accessControl.passed && vehicleReadback.summary.passed && handoverReadback.summary.passed,
}
writeJson(output, 'upload-summary.json', summary)
console.table([uploadSummary, { ...vehicleReadback.summary, kind: 'vehicleReadback' }, { ...handoverReadback.summary, kind: 'handoverReadback' }])
console.log(`[P06] overall ${summary.passed ? 'PASS' : 'FAIL'} -> ${output}`)
assert.ok(summary.passed, 'P06 上传/回读核对未通过，请查看逐次报告')
