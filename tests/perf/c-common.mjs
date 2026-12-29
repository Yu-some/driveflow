import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdirSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { performance } from 'node:perf_hooks'
import assert from 'node:assert/strict'

export const env = process.env
export const perfHost = env.PERF_HOST || '127.0.0.1'
export const perfPort = Number(env.PERF_PORT || 18103)
export const dbHost = env.DB_HOST || '127.0.0.1'
export const dbPort = Number(env.DB_PORT || 15307)
export const dbName = env.PERF_DB || 'driveflow_perf'
export const apiBase = `http://${perfHost}:${perfPort}/api/v1`
export const userPrefix = env.PERF_USER_PREFIX || 'perf'
export const outputRoot = resolve(env.PERF_C_OUT || 'server/target/perf-c')

export function sql(query, database = dbName) {
  return execFileSync(env.MYSQL || 'mysql', [
    '--no-defaults', '--default-character-set=utf8mb4', '--host=' + dbHost, '--port=' + dbPort,
    '-u', env.DB_USER || 'driveflow',
    '-N', '-B', database, '-e', query,
  ], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD || '' } }).replaceAll('\r\n', '\n').trim()
}

export function assertPerfDatabase() {
  assert.match(dbName, /^driveflow_perf(?:_[a-zA-Z0-9]+)?$/, 'PERF_DB 必须是隔离的性能测试库 driveflow_perf*')
  assert.equal(sql('SELECT DATABASE()', dbName), dbName)
}

export function validatePrefix() {
  assert.match(userPrefix, /^[a-z][a-z0-9_-]{0,12}$/i, 'PERF_USER_PREFIX 只能使用字母、数字、下划线和连字符')
}

export function outputDirectory(label) {
  const dir = resolve(outputRoot, label + '-' + new Date().toISOString().replaceAll(':', '').replaceAll('.', ''))
  mkdirSync(dir, { recursive: true })
  return dir
}

export function writeJson(directory, name, value) {
  const target = resolve(directory, name)
  writeFileSync(target, JSON.stringify(value, null, 2) + '\n')
  return target
}

export function writeJsonLines(directory, name, rows) {
  const target = resolve(directory, name)
  writeFileSync(target, rows.map(row => JSON.stringify(row)).join('\n') + (rows.length ? '\n' : ''))
  return target
}

export function sha256(value) {
  return createHash('sha256').update(value).digest('hex')
}

export function percentile(sorted, ratio) {
  if (!sorted.length) return null
  return sorted[Math.ceil(ratio * sorted.length) - 1]
}

export function round(value, digits = 2) {
  if (value === null || value === undefined || !Number.isFinite(value)) return null
  const factor = 10 ** digits
  return Math.round(value * factor) / factor
}

/** 耗时统计只对业务成功的请求调用；TPS 的分母固定为采样秒数。 */
export function stats(latencies, totalRequests, seconds) {
  const sorted = [...latencies].sort((a, b) => a - b)
  const count = sorted.length
  return {
    total: totalRequests,
    success: count,
    meanMs: count ? round(sorted.reduce((a, b) => a + b, 0) / count) : null,
    p90Ms: percentile(sorted, 0.9),
    p99Ms: percentile(sorted, 0.99),
    maxMs: count ? round(sorted[count - 1]) : null,
    tps: seconds > 0 ? round(totalRequests / seconds) : null,
    successTps: seconds > 0 ? round(count / seconds) : null,
  }
}

export function sleep(ms) {
  return new Promise(resolveSleep => setTimeout(resolveSleep, ms))
}

export async function jsonRequest(path, { method = 'GET', token, body, timeoutMs = 10_000 } = {}) {
  const started = performance.now()
  const headers = { Accept: 'application/json' }
  if (token) headers.Authorization = 'Bearer ' + token
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  try {
    const response = await fetch(apiBase + path, {
      method, headers, redirect: 'error', signal: AbortSignal.timeout(timeoutMs),
      body: body === undefined ? undefined : JSON.stringify(body),
    })
    const text = await response.text()
    let payload
    try { payload = JSON.parse(text) } catch { payload = null }
    return { ms: performance.now() - started, status: response.status, payload }
  } catch (error) {
    return {
      ms: performance.now() - started, status: 0, payload: null,
      error: error?.name === 'TimeoutError' ? 'timeout' : String(error?.cause?.code || error?.message || error),
    }
  }
}

export async function login(username, password, timeoutMs) {
  return jsonRequest('/auth/login', { method: 'POST', body: { username, password }, timeoutMs })
}

export function decodeJwtPayload(token) {
  const parts = String(token).split('.')
  assert.equal(parts.length, 3, 'JWT 必须是三段')
  return JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8'))
}

/**
 * 为 P08/P10 建立每人一次登录的独立会话池。返回对象含原始令牌仅供调用方在内存中发请求，
 * 调用方不得把它们写入报告、日志或仓库。默认只在登录阶段使用给定并发，之后由压测脚本持有。
 */
export async function openIndependentSessions(accounts, { concurrency = 20, timeoutMs = 15_000 } = {}) {
  assert.ok(accounts.length > 0, '会话池不能为空')
  assert.equal(new Set(accounts.map(account => account.username)).size, accounts.length, '会话账号必须唯一')
  const sessions = new Array(accounts.length)
  let next = 0
  async function worker() {
    while (next < accounts.length) {
      const index = next++
      const account = accounts[index]
      const response = await login(account.username, account.password, timeoutMs)
      assert.equal(response.status, 200, `${account.username} 登录失败: HTTP ${response.status} ${response.error || ''}`)
      assert.equal(response.payload?.code, 'OK', `${account.username} 登录业务码异常`)
      const data = response.payload.data
      assert.ok(data?.accessToken && data?.expiresAt && data?.user, `${account.username} 登录响应不完整`)
      const user = data.user
      assert.equal(user.username, account.username)
      if (account.expectedRole) assert.equal(user.role, account.expectedRole)
      if (Object.hasOwn(account, 'expectedStoreId')) assert.equal(user.storeId ?? null, account.expectedStoreId)
      const claims = decodeJwtPayload(data.accessToken)
      assert.equal(String(claims.sub), String(user.id), `${account.username} JWT sub 与响应身份不一致`)
      assert.ok(Number.isInteger(Number(claims.version)), `${account.username} JWT 缺少会话版本`)
      sessions[index] = { username: account.username, token: data.accessToken,
        tokenHash: sha256(data.accessToken), user, claims }
    }
  }
  await Promise.all(Array.from({ length: Math.min(concurrency, accounts.length) }, worker))
  assert.equal(new Set(sessions.map(session => session.user.id)).size, accounts.length, '会话用户 ID 必须互不相同')
  assert.equal(new Set(sessions.map(session => session.tokenHash)).size, accounts.length, '每个账号必须独立签发令牌')
  return sessions
}

export function loginCredentials() {
  const password = env.PERF_PASSWORD || env.DEMO_USER_PASSWORD
  assert.ok(password, '请设置 DEMO_USER_PASSWORD 或 PERF_PASSWORD')
  const adminPassword = env.PERF_ADMIN_PASSWORD || env.DEMO_ADMIN_PASSWORD || password
  return { userPassword: password, adminUsername: env.PERF_ADMIN_USERNAME || 'admin', adminPassword }
}
