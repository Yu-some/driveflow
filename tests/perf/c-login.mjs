import assert from 'node:assert/strict'
import { performance } from 'node:perf_hooks'
import {
  apiBase, assertPerfDatabase, dbName, decodeJwtPayload, env, jsonRequest, loginCredentials,
  outputDirectory, round, sha256, sql, stats, userPrefix, validatePrefix, writeJson, writeJsonLines,
} from './c-common.mjs'

/**
 * NFR09 / P02、P03：不同有效账号的登录压测。
 * 每轮默认 50 并发、预热 30 秒、稳定采样 120 秒，重复 3 轮；仅保存耗时与假名索引，不落盘令牌。
 */
assertPerfDatabase()
validatePrefix()
const { userPassword } = loginCredentials()
const clients = Number(env.PERF_CLIENTS || 50)
const warmSec = Number(env.PERF_WARM_SEC ?? 30)
const sampleSec = Number(env.PERF_SAMPLE_SEC ?? 120)
const rounds = Number(env.PERF_ROUNDS || 3)
const p90LimitMs = Number(env.PERF_LOGIN_P90_MS || 1000)
assert.ok(Number.isInteger(clients) && clients >= 2, 'PERF_CLIENTS 至少为 2')
assert.ok(Number.isFinite(warmSec) && warmSec >= 0, 'PERF_WARM_SEC 非法')
assert.ok(Number.isFinite(sampleSec) && sampleSec > 0, 'PERF_SAMPLE_SEC 非法')
assert.ok(Number.isInteger(rounds) && rounds >= 1, 'PERF_ROUNDS 非法')

// A 组正式历史快照使用 perfuser0…，C 的本地种子使用 perf00000…；同一前缀规则兼容两种编号。
const pattern = `^${userPrefix}[0-9]+$`
const accounts = sql(`SELECT id,username FROM user_account
  WHERE username REGEXP '${pattern}' AND role='USER' AND status='ACTIVE' ORDER BY username,id`)
  .split('\n').filter(Boolean).map(line => {
    const [id, username] = line.split('\t')
    return { id: Number(id), username }
  })
assert.ok(accounts.length >= clients, `至少需要 ${clients} 个有效普通账号，请先运行 c-seed.mjs`)

const output = outputDirectory('c-login')
const startedAt = new Date().toISOString()
const seenTokenOwners = new Map()
const exercisedSubjects = new Set()
const roundResults = []

function validateLogin(response, account) {
  if (response.error) return { technical: true, reason: response.error }
  if (response.status >= 500) return { technical: true, reason: 'HTTP_' + response.status }
  if (response.status !== 200 || response.payload?.code !== 'OK') {
    return { technical: false, reason: 'UNEXPECTED_' + response.status + '_' + (response.payload?.code || 'NO_CODE') }
  }
  try {
    const data = response.payload.data
    assert.ok(data && typeof data.accessToken === 'string' && typeof data.expiresAt === 'string')
    const user = data.user
    assert.ok(user && user.id === String(account.id) && user.username === account.username,
      '登录响应身份与请求账号不一致')
    assert.equal(user.role, 'USER')
    assert.equal(user.status, 'ACTIVE')
    assert.equal(Object.hasOwn(user, 'passwordHash'), false, '登录响应泄露密码摘要字段')
    assert.equal(Object.hasOwn(user, 'tokenVersion'), false, '登录响应泄露会话版本字段')
    assert.equal(Object.hasOwn(user, 'phone'), false, '无电话的测试账号不应返回 phone')
    const claims = decodeJwtPayload(data.accessToken)
    assert.equal(claims.iss, 'driveflow')
    assert.equal(claims.sub, String(account.id))
    assert.equal(Number(claims.version), 0)
    assert.ok(Date.parse(data.expiresAt) > Date.now(), '登录响应 expiresAt 已过期')
    assert.ok(Number(claims.exp) * 1000 > Date.now(), 'JWT exp 已过期')
    const tokenHash = sha256(data.accessToken)
    const priorOwner = seenTokenOwners.get(tokenHash)
    if (priorOwner !== undefined && priorOwner !== account.id) {
      throw new Error('不同账号收到相同令牌')
    }
    seenTokenOwners.set(tokenHash, account.id)
    exercisedSubjects.add(account.id)
    return { ok: true, technical: false, reason: null }
  } catch (error) {
    return { technical: false, reason: 'IDENTITY_CHECK: ' + error.message }
  }
}

for (let roundNo = 1; roundNo <= rounds; roundNo++) {
  const records = []
  let cursor = (roundNo - 1) * 997 % accounts.length
  const wallStart = performance.now()
  const warmMs = warmSec * 1000
  const sampleEndMs = (warmSec + sampleSec) * 1000
  console.log(`[NFR09] round ${roundNo}/${rounds}: ${clients} clients, warmup ${warmSec}s, sample ${sampleSec}s`)
  const workers = Array.from({ length: clients }, async () => {
    while (true) {
      const started = performance.now()
      if (started - wallStart >= sampleEndMs) break
      const index = cursor++
      const account = accounts[index % accounts.length]
      const phase = started - wallStart < warmMs ? 'warmup' : 'sample'
      const response = await jsonRequest('/auth/login', {
        method: 'POST', body: { username: account.username, password: userPassword }, timeoutMs: 15_000,
      })
      const elapsed = performance.now() - started
      const check = validateLogin(response, account)
      records.push({
        phase, ms: round(elapsed, 3), ok: check.ok === true, technical: check.technical,
        status: response.status, code: response.payload?.code ?? null, accountIndex: index % accounts.length,
        reason: check.reason,
      })
    }
  })
  await Promise.all(workers)
  const warmup = records.filter(record => record.phase === 'warmup')
  const sampled = records.filter(record => record.phase === 'sample')
  const succeeded = sampled.filter(record => record.ok)
  const technicalErrors = sampled.filter(record => record.technical).length
  const invalidResponses = sampled.filter(record => !record.ok && !record.technical)
  const warmupFailures = warmup.filter(record => !record.ok).length
  const technicalErrorRate = sampled.length ? round(100 * technicalErrors / sampled.length, 4) : 100
  const latency = stats(succeeded.map(record => record.ms), sampled.length, sampleSec)
  const reasons = Object.fromEntries([...new Set(records.filter(r => r.reason).map(r => r.reason))]
    .map(reason => [reason, records.filter(r => r.reason === reason).length]))
  const result = {
    round: roundNo,
    clients,
    warmupSeconds: warmSec,
    sampleSeconds: sampleSec,
    warmupRequests: warmup.length,
    warmupFailures,
    sampledRequests: sampled.length,
    success: succeeded.length,
    technicalErrors,
    unexpectedResponses: invalidResponses.length,
    technicalErrorRatePercent: technicalErrorRate,
    ...latency,
    distinctAccounts: new Set(records.map(r => r.accountIndex)).size,
    reasons,
    p90LimitMs,
    passed: succeeded.length > 0 && technicalErrorRate < 1 && invalidResponses.length === 0
      && warmupFailures === 0 && latency.p90Ms <= p90LimitMs,
  }
  roundResults.push(result)
  writeJsonLines(output, `round-${roundNo}-samples.jsonl`, records)
  writeJson(output, `round-${roundNo}.json`, result)
  console.table([result])
  console.log(`[NFR09] round ${roundNo} ${result.passed ? 'PASS' : 'FAIL'} mean=${result.meanMs}ms p90=${result.p90Ms}ms tps=${result.tps}`)
}

const overall = {
  requirement: 'NFR09 / P02 / P03',
  apiBase,
  database: dbName,
  startedAt,
  endedAt: new Date().toISOString(),
  accountsAvailable: accounts.length,
  rounds: roundResults,
  distinctAccountsExercised: exercisedSubjects.size,
  distinctTokenHashesValidated: seenTokenOwners.size,
  passed: roundResults.every(result => result.passed),
}
writeJson(output, 'login-summary.json', overall)
console.log(`[NFR09] overall ${overall.passed ? 'PASS' : 'FAIL'} -> ${output}`)
assert.ok(overall.passed, 'NFR09 登录压测未通过，请查看逐轮报告')
