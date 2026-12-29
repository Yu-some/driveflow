// C 为 P08/P10 提供的独立普通用户会话池。每人只登录一次，后续请求复用各自令牌。
// 原始令牌只保存在进程内存；落盘汇总只含用户编号范围、数量、角色和耗时。
import assert from 'node:assert/strict'
import {
  assertPerfDatabase, dbName, env, jsonRequest, loginCredentials, openIndependentSessions,
  outputDirectory, perfHost, perfPort, round, sql, userPrefix, validatePrefix, writeJson,
} from './c-common.mjs'

assertPerfDatabase()
validatePrefix()
const requested = Number(env.PERF_SESSION_USERS || 200)
const concurrency = Number(env.PERF_SESSION_CONCURRENCY || 20)
assert.ok(Number.isInteger(requested) && requested > 0 && requested <= 1000, 'PERF_SESSION_USERS 须为 1～1000')
assert.ok(Number.isInteger(concurrency) && concurrency > 0 && concurrency <= 100, 'PERF_SESSION_CONCURRENCY 须为 1～100')
const { userPassword } = loginCredentials()
const rows = sql(`SELECT id,username FROM user_account
  WHERE role='USER' AND status='ACTIVE' AND store_id IS NULL
    AND username REGEXP '^${userPrefix}[0-9]+$'
  ORDER BY id LIMIT ${requested}`).split('\n').filter(Boolean).map(line => {
  const [id, username] = line.split('\t')
  return { id, username }
})
assert.equal(rows.length, requested,
  `需要 ${requested} 个 ${userPrefix} 普通账号，实际找到 ${rows.length}；请先准备独立账号`)

const startedAt = new Date().toISOString()
const started = performance.now()
const sessions = await openIndependentSessions(rows.map(row => ({
  username: row.username, password: userPassword, expectedRole: 'USER', expectedStoreId: null,
})), { concurrency })
const loginMs = performance.now() - started
const probeStarted = performance.now()
const probes = await Promise.all(sessions.map(session =>
  jsonRequest('/orders?size=1&page=1', { token: session.token })))
const probeMs = performance.now() - probeStarted
const probeSuccess = probes.filter(result => result.status === 200 && result.payload?.code === 'OK').length
assert.equal(probeSuccess, requested, '所有独立会话都必须能用本人令牌查询本人订单')
assert.deepEqual(new Set(sessions.map(session => session.user.id)), new Set(rows.map(row => row.id)))

const directory = outputDirectory('c-session-pool')
const summary = {
  purpose: 'P08/P10 独立普通用户会话池',
  apiBase: `http://${perfHost}:${perfPort}/api/v1`,
  database: dbName,
  startedAt, endedAt: new Date().toISOString(),
  requested, established: sessions.length,
  uniqueUserIds: new Set(sessions.map(session => session.user.id)).size,
  uniqueTokenHashes: new Set(sessions.map(session => session.tokenHash)).size,
  allRoleUser: sessions.every(session => session.user.role === 'USER'),
  allHeadquartersScope: sessions.every(session => (session.user.storeId ?? null) === null),
  loginMs: round(loginMs), loginConcurrency: concurrency,
  probePath: 'GET /orders?size=1&page=1',
  probeSuccess, probeMs: round(probeMs),
  note: '每个账号仅登录一次；令牌未落盘。该脚本只证明独立会话可用，不代替 P08/P10 业务负载与库存断言。',
}
writeJson(directory, 'session-pool-summary.json', summary)
console.log(`[session-pool] ${summary.established}/${requested} independent USER sessions, probes ${probeSuccess}/${requested}, login ${summary.loginMs} ms`)
console.log('[session-pool] -> ' + directory)
