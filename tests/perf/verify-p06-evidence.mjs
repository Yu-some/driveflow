import { createHash } from 'node:crypto'
import { existsSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { basename, resolve } from 'node:path'

/**
 * 独立复核一份 P06 upload-summary.json 与回读目录的一致性。
 * 该脚本只做 AI/程序可验证的核对，不产生、不替代 B、D 的人工确认。
 *
 * 用法：
 *   node tests/perf/verify-p06-evidence.mjs <upload-summary.json> <readback-dir> [manifest.json] [report.json]
 */
const [summaryArg, readbackArg, manifestArg, reportArg] = process.argv.slice(2)
if (!summaryArg || !readbackArg) {
  console.error('用法: node tests/perf/verify-p06-evidence.mjs <upload-summary.json> <readback-dir> [manifest.json] [report.json]')
  process.exit(2)
}

const summaryPath = resolve(summaryArg)
const readbackDir = resolve(readbackArg)
const manifestPath = manifestArg ? resolve(manifestArg) : null
const reportPath = reportArg ? resolve(reportArg) : null
const failures = []
function check(condition, message) {
  if (!condition) failures.push(message)
}
function sha256(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}
function readJson(path) {
  return JSON.parse(readFileSync(path, 'utf8').replace(/^\uFEFF/, ''))
}
function round(value, digits = 2) {
  if (value === null || value === undefined || !Number.isFinite(value)) return null
  const factor = 10 ** digits
  return Math.round(value * factor) / factor
}
function percentile(sorted, ratio) {
  if (!sorted.length) return null
  return sorted[Math.ceil(ratio * sorted.length) - 1]
}
function localStats(times) {
  const sorted = [...times].sort((a, b) => a - b)
  return {
    meanMs: times.length ? round(times.reduce((a, b) => a + b, 0) / times.length) : null,
    p90Ms: percentile(sorted, 0.9),
    p99Ms: percentile(sorted, 0.99),
    maxMs: sorted.length ? round(sorted.at(-1)) : null,
  }
}
function sameRounded(actual, expected, tolerance = 0.02) {
  return actual === expected || (typeof actual === 'number' && typeof expected === 'number'
    && Math.abs(actual - expected) <= tolerance)
}
function isPrivateIpv4(address) {
  const octets = String(address).split('.').map(Number)
  return octets.length === 4 && octets.every(value => Number.isInteger(value) && value >= 0 && value <= 255)
    && (octets[0] === 10
      || (octets[0] === 172 && octets[1] >= 16 && octets[1] <= 31)
      || (octets[0] === 192 && octets[1] === 168))
}

const summary = readJson(summaryPath)
const fixtureBytes = Number(summary.fixtures?.bytesPerFile)
const files = Array.isArray(summary.files) ? summary.files : []
const upload = summary.upload || {}
const network = summary.network || {}

check(summary.requirement === 'NFR25 / P06 图片上传与回读', 'requirement 字段不是本轮 NFR25/P06 标识')
check(summary.passed === true, 'summary.passed 不是 true')
check(summary.acceptance?.formalP06 === true, 'acceptance.formalP06 不是 true')
check(Number.isInteger(fixtureBytes) && fixtureBytes === 5_242_880, 'fixtures.bytesPerFile 不是 5,242,880')
check(/^[0-9a-f]{64}$/.test(summary.fixtures?.pngSha256 || ''), 'PNG 夹具 SHA-256 无效')
check(/^[0-9a-f]{64}$/.test(summary.fixtures?.jpegSha256 || ''), 'JPEG 夹具 SHA-256 无效')
check(files.length === 30, `上传样本数应为 30，实际 ${files.length}`)
check(network.apiHost === network.targetHost, 'network.apiHost 与 targetHost 不一致')
check(isPrivateIpv4(network.apiHost), 'network.apiHost 不是私有 IPv4')
check(network.loopbackTarget === false, 'network.loopbackTarget 不是 false')
check(network.sameHostTarget === false, 'network.sameHostTarget 不是 false')
check(network.sameSubnetTarget === true, 'network.sameSubnetTarget 不是 true')
check(Boolean(network.hostname && network.adapter && network.linkType && Number(network.linkSpeedMbps) > 0),
  'network 缺少主机名、网卡、连接方式或协商带宽')
check(Boolean(network.egressSourceAddress && network.egressInterface), 'network 缺少 B 端出口地址或接口')
check(Array.isArray(network.localAddresses) && network.localAddresses.length > 0, 'network.localAddresses 为空')

const seenIds = new Set()
for (const [index, file] of files.entries()) {
  const label = `files[${index}]`
  check(file.index === index + 1, `${label}.index 不是顺序编号`)
  check(file.ok === true && file.technical === false, `${label} 不是成功且无技术错误`)
  check(file.status === 201 && file.code === 'OK', `${label} 状态不是 HTTP 201 / code=OK`)
  check(file.bytes === fixtureBytes, `${label}.bytes 不是 ${fixtureBytes}`)
  check(file.mime === (file.format === 'PNG' ? 'image/png' : 'image/jpeg'), `${label} MIME 与格式不一致`)
  check(file.sha256 === (file.format === 'PNG' ? summary.fixtures.pngSha256 : summary.fixtures.jpegSha256),
    `${label} SHA-256 与声明夹具不一致`)
  check(/^[1-9]\d*$/.test(String(file.id)) && !seenIds.has(String(file.id)), `${label}.id 非法或重复`)
  seenIds.add(String(file.id))
}
const vehicles = files.filter(file => file.scope === 'VEHICLE')
const handovers = files.filter(file => file.scope === 'HANDOVER')
check(vehicles.length === 15 && handovers.length === 15, '上传用途分布不是 15 VEHICLE + 15 HANDOVER')
check(files.filter(file => file.format === 'PNG').length === 15
  && files.filter(file => file.format === 'JPEG').length === 15, 'PNG/JPEG 数量不是 15/15')

const uploadTimes = files.filter(file => file.ok).map(file => Number(file.ms))
const uploadTimesSorted = uploadTimes.sort((a, b) => a - b)
const uploadStats = localStats(uploadTimesSorted)
const uploadTechnicalErrors = files.filter(file => file.technical).length
const uploadUnexpectedErrors = files.filter(file => !file.ok && !file.technical).length
const uploadTotalMs = files.reduce((sum, file) => sum + Number(file.ms), 0)
const uploadTotalBytes = files.length * fixtureBytes
const uploadEffectiveMiB = uploadTotalMs > 0 ? round((uploadTotalBytes / 1024 / 1024) / (uploadTotalMs / 1000), 2) : null
check(upload.total === files.length, 'upload.total 与 files 数不一致')
check(upload.success === uploadTimes.length, 'upload.success 与实际成功数不一致')
check(upload.technicalErrors === uploadTechnicalErrors && uploadTechnicalErrors === 0, 'upload.technicalErrors 不一致或非 0')
check(upload.unexpectedErrors === uploadUnexpectedErrors && uploadUnexpectedErrors === 0, 'upload.unexpectedErrors 不一致或非 0')
check(upload.technicalErrorRatePercent === 0, 'upload.technicalErrorRatePercent 不是 0')
check(uploadTotalBytes === 157_286_400, '30 个文件合计字节数不是 157,286,400')
check(upload.totalBytes === uploadTotalBytes, 'upload.totalBytes 与实际总字节数不一致')
check(sameRounded(upload.meanMs, uploadStats.meanMs), `upload.meanMs 不一致（声明 ${upload.meanMs} / 重算 ${uploadStats.meanMs}）`)
check(sameRounded(upload.p90Ms, uploadStats.p90Ms), `upload.p90Ms 不一致（声明 ${upload.p90Ms} / 重算 ${uploadStats.p90Ms}）`)
check(sameRounded(upload.p99Ms, uploadStats.p99Ms), `upload.p99Ms 不一致（声明 ${upload.p99Ms} / 重算 ${uploadStats.p99Ms}）`)
check(sameRounded(upload.maxMs, uploadStats.maxMs), `upload.maxMs 不一致（声明 ${upload.maxMs} / 重算 ${uploadStats.maxMs}）`)
check(sameRounded(upload.effectiveMiBPerSecond, uploadEffectiveMiB, 0.05),
  `upload.effectiveMiBPerSecond 不一致（声明 ${upload.effectiveMiBPerSecond} / 重算 ${uploadEffectiveMiB}）`)
check(Number(upload.p90LimitMs) <= 3000 && Number(upload.p90Ms) <= Number(upload.p90LimitMs),
  '上传 P90 未满足 ≤3,000 ms')
check(upload.passed === true, 'upload.passed 不是 true')

function verifyReadback(name, items) {
  const block = summary.readback?.[name] || {}
  const rows = Array.isArray(block.rows) ? block.rows : []
  const byId = new Map(rows.map(row => [String(row.id), row]))
  check(rows.length === items.length, `${name} 回读行数 ${rows.length} 不等于上传数 ${items.length}`)
  for (const item of items) {
    const row = byId.get(String(item.id))
    check(Boolean(row), `${name} 缺少文件 ${item.id} 的回读记录`)
    if (!row) continue
    check(row.status === 200 && row.ok === true && row.error === null, `${name} 文件 ${item.id} 回读未成功`)
    check(row.bytes === fixtureBytes, `${name} 文件 ${item.id} 回读字节数不是 ${fixtureBytes}`)
    check(row.sha256Matched === true, `${name} 文件 ${item.id} 未标记 SHA-256 一致`)
    check(row.format === item.format, `${name} 文件 ${item.id} 格式不一致`)
    check(typeof row.savedAs === 'string' && row.savedAs.startsWith('readback/'),
      `${name} 文件 ${item.id} 缺少 readback/ 归档路径`)
  }
  const times = rows.filter(row => row.ok).map(row => Number(row.ms))
  const stats = localStats(times)
  const declared = block.summary || {}
  check(declared.total === rows.length, `${name}.summary.total 不一致`)
  check(declared.verified === rows.filter(row => row.ok).length, `${name}.summary.verified 不一致`)
  check(sameRounded(declared.meanMs, stats.meanMs), `${name}.summary.meanMs 不一致`)
  check(sameRounded(declared.p90Ms, stats.p90Ms), `${name}.summary.p90Ms 不一致`)
  check(sameRounded(declared.maxMs, stats.maxMs), `${name}.summary.maxMs 不一致`)
  check(declared.passed === true, `${name}.summary.passed 不是 true`)
  return { declared, recomputed: stats, rows }
}
const vehicleCheck = verifyReadback('vehicle', vehicles)
const handoverCheck = verifyReadback('handover', handovers)
check(summary.accessControl?.anonymousStatus === 401 && summary.accessControl?.passed === true,
  '匿名读取交接照片的 401 抽查未通过')

const diskEntries = existsSync(readbackDir) ? readdirSync(readbackDir, { withFileTypes: true }) : []
const diskFiles = diskEntries.filter(entry => entry.isFile()).map(entry => entry.name).sort()
const nonFileEntries = diskEntries.filter(entry => !entry.isFile()).map(entry => entry.name)
const readbackRows = [...(summary.readback?.vehicle?.rows || []), ...(summary.readback?.handover?.rows || [])]
const rowsByName = new Map(readbackRows.map(row => [basename(row.savedAs || ''), row]))
const expectedNames = [...rowsByName.keys()].sort()
check(nonFileEntries.length === 0, `readback 目录存在子目录: ${nonFileEntries.join(', ')}`)
check(diskFiles.length === 30, `readback 目录文件数应为 30，实际 ${diskFiles.length}`)
check(JSON.stringify(diskFiles) === JSON.stringify(expectedNames), 'readback 目录文件名与 summary 的 savedAs 集合不一致')

let diskBytes = 0
let diskShaMatches = 0
let pngMagicOk = 0
let jpegMagicOk = 0
const actualHashes = new Map()
for (const name of diskFiles) {
  const row = rowsByName.get(name)
  const bytes = readFileSync(resolve(readbackDir, name))
  const digest = sha256(bytes)
  actualHashes.set(name, { bytes: bytes.length, sha256: digest })
  diskBytes += bytes.length
  if (row) {
    const expected = row.format === 'PNG' ? summary.fixtures.pngSha256 : summary.fixtures.jpegSha256
    if (digest === expected) diskShaMatches++
    check(digest === expected, `${name} 的磁盘 SHA-256 与源夹具不一致`)
    check(bytes.length === fixtureBytes, `${name} 的磁盘字节数不是 ${fixtureBytes}`)
    if (row.format === 'PNG') {
      const ok = bytes.subarray(0, 8).toString('hex') === '89504e470d0a1a0a'
      if (ok) pngMagicOk++
      check(ok, `${name} 不是 PNG 魔数`)
    } else {
      const ok = bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff
      if (ok) jpegMagicOk++
      check(ok, `${name} 不是 JPEG 魔数`)
    }
  }
}
check(diskBytes === 157_286_400, `readback 目录总字节数不是 157,286,400，实际 ${diskBytes}`)
check(diskShaMatches === 30, `磁盘 SHA-256 与源夹具一致的文件数为 ${diskShaMatches}/30`)

let manifestChecked = null
if (manifestPath) {
  const manifest = readJson(manifestPath)
  const manifestRows = Array.isArray(manifest) ? manifest : []
  check(manifestRows.length === 30, `manifest 条数应为 30，实际 ${manifestRows.length}`)
  let matched = 0
  for (const entry of manifestRows) {
    const name = basename(String(entry.file || ''))
    const actual = actualHashes.get(name)
    const ok = actual && actual.bytes === entry.bytes && actual.sha256 === entry.sha256
    if (ok) matched++
    check(ok, `manifest 条目 ${entry.file} 与磁盘文件不一致`)
  }
  check(matched === 30, `manifest 与磁盘一致的文件数为 ${matched}/30`)
  manifestChecked = { rows: manifestRows.length, matched }
}

const report = {
  verificationType: 'AI-assisted independent consistency check; NOT B/D human acceptance',
  checkedAt: new Date().toISOString(),
  inputs: {
    summary: summaryPath,
    readbackDir,
    manifest: manifestPath,
  },
  verdict: {
    passed: failures.length === 0,
    failureCount: failures.length,
  },
  summaryFields: {
    requirement: summary.requirement,
    passed: summary.passed,
    formalP06: summary.acceptance?.formalP06,
    apiBase: summary.apiBase,
    databaseAccess: summary.databaseAccess,
    apiHost: network.apiHost,
    egressInterface: network.egressInterface,
    egressSourceAddress: network.egressSourceAddress,
    adapter: network.adapter,
    linkType: network.linkType,
    linkSpeedMbps: network.linkSpeedMbps,
    sameHostTarget: network.sameHostTarget,
    sameSubnetTarget: network.sameSubnetTarget,
  },
  upload: {
    declared: {
      total: upload.total, success: upload.success, technicalErrors: upload.technicalErrors,
      unexpectedErrors: upload.unexpectedErrors, technicalErrorRatePercent: upload.technicalErrorRatePercent,
      meanMs: upload.meanMs, p90Ms: upload.p90Ms, p99Ms: upload.p99Ms, maxMs: upload.maxMs,
      p90LimitMs: upload.p90LimitMs, totalBytes: upload.totalBytes,
      effectiveMiBPerSecond: upload.effectiveMiBPerSecond,
    },
    recomputed: { ...uploadStats, totalBytes: uploadTotalBytes, effectiveMiBPerSecond: uploadEffectiveMiB },
    byScope: { VEHICLE: vehicles.length, HANDOVER: handovers.length },
    byFormat: {
      PNG: files.filter(file => file.format === 'PNG').length,
      JPEG: files.filter(file => file.format === 'JPEG').length,
    },
    ids: files.map(file => String(file.id)),
  },
  readback: {
    vehicle: {
      declared: vehicleCheck.declared,
      recomputed: vehicleCheck.recomputed,
      rows: vehicleCheck.rows.length,
    },
    handover: {
      declared: handoverCheck.declared,
      recomputed: handoverCheck.recomputed,
      rows: handoverCheck.rows.length,
    },
    accessControl: summary.accessControl,
  },
  disk: {
    files: diskFiles.length,
    bytes: diskBytes,
    sha256MatchesSourceFixtures: diskShaMatches,
    pngMagicOk,
    jpegMagicOk,
    extraEntries: nonFileEntries,
    manifest: manifestChecked,
  },
  failures,
}
const serialized = JSON.stringify(report, null, 2) + '\n'
if (reportArg) writeFileSync(reportPath, serialized)
console.log(serialized.trimEnd())
process.exitCode = failures.length === 0 ? 0 : 1
