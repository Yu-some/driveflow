import assert from 'node:assert/strict'
import {
  assertPerfDatabase, dbName, env, outputDirectory, sql, userPrefix, validatePrefix, writeJson,
} from './c-common.mjs'

/**
 * NFR19 / P03：准备至少 10,000 个虚构普通用户。
 * 仅操作隔离性能库；密码摘要从演示用户 driver 复制，不输出或写入任何明文口令/令牌。
 */
assertPerfDatabase()
validatePrefix()
const expected = Number(env.PERF_USERS || 10_000)
assert.ok(Number.isInteger(expected) && expected >= 1 && expected <= 99_999, 'PERF_USERS 须在 1～99999 之间')

const baseHash = sql("SELECT password_hash FROM user_account WHERE username='driver' AND status='ACTIVE' LIMIT 1")
assert.match(baseHash, /^\$2[aby]\$/, '隔离性能库须先启用 DEMO_ENABLED 创建 driver 演示账号')

const digits = '(SELECT 0 AS d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 '
  + 'UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)'
const sequence = `(
  SELECT a.d + b.d * 10 + c.d * 100 + e.d * 1000 AS n
  FROM ${digits} a CROSS JOIN ${digits} b CROSS JOIN ${digits} c CROSS JOIN ${digits} e
)`
sql(`INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status)
  SELECT CONCAT('${userPrefix}',LPAD(n,5,'0')), '${baseHash}',
         CONCAT('性能用户',LPAD(n,5,'0')), 'USER', 'ACTIVE'
  FROM ${sequence} seq WHERE seq.n < ${expected}`)

const pattern = `^${userPrefix}[0-9]{5}$`
const [total, activeUsers, distinctNames, copiedHash, minId, maxId] = sql(
  `SELECT COUNT(*), SUM(role='USER' AND status='ACTIVE'), COUNT(DISTINCT username),
          SUM(password_hash='${baseHash}'), MIN(id), MAX(id)
   FROM user_account WHERE username REGEXP '${pattern}'`,
).split('\t')
const samples = sql(`SELECT id,username,nickname,role,status FROM user_account
  WHERE username IN ('${userPrefix}${'00000'}','${userPrefix}${'01876'}','${userPrefix}${'03751'}','${userPrefix}${'05626'}','${userPrefix}${'07501'}','${userPrefix}${'09376'}')
  ORDER BY username`).split('\n').filter(Boolean).map(line => {
  const [id, username, nickname, role, status] = line.split('\t')
  return { id: Number(id), username, nickname, role, status }
})

const result = {
  requirement: 'NFR19 / P03',
  database: dbName,
  prefix: userPrefix,
  expectedMinimum: expected,
  rows: Number(total),
  activeUserRows: Number(activeUsers),
  distinctUsernames: Number(distinctNames),
  rowsWithCopiedPasswordHash: Number(copiedHash),
  idRange: { min: Number(minId), max: Number(maxId) },
  passwordHashCopiedFromDemoFixture: true,
  samples,
  passed: Number(total) >= expected && Number(total) === Number(activeUsers)
    && Number(total) === Number(distinctNames) && Number(total) === Number(copiedHash),
}
assert.ok(result.passed, '用户种子数量、角色、状态、唯一用户名或摘要核对失败')
const output = outputDirectory('c-seed')
writeJson(output, 'seed-summary.json', result)
console.table({ rows: result.rows, active: result.activeUserRows, distinct: result.distinctUsernames, copiedHash: result.rowsWithCopiedPasswordHash })
console.log(output)
