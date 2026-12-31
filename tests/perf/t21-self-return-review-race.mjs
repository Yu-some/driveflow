// T21 自助还车并发复核回归：两个不同的总部管理员用不同的幂等键，同时通过同一份待复核申请。
// 只允许在专用隔离库上运行；脚本会写虚构驾照夹具、前台车辆和订单，不连接正式业务库。
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const env = process.env
const db = env.DB_NAME || ''
assert.match(db, /^driveflow_(t21_race|test)$/, '只允许专用隔离库 driveflow_t21_race / driveflow_test')
assert.ok(env.DB_PASSWORD && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD, '缺少隔离库或虚构演示账号配置')
const port = Number(env.PERF_PORT || 18260)

const mysqlArgs = ['--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', String(env.DB_PORT || 3306),
  '-u', env.DB_USER || 'driveflow', db, '-N', '-B']
const sql = input => execFileSync(env.MYSQL || 'mysql', mysqlArgs, {
  input, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, env: { ...env, MYSQL_PWD: env.DB_PASSWORD }
}).trim()
const rows = input => {
  const text = sql(input)
  return text ? text.split(/\r?\n/).map(row => row.split('\t')) : []
}
const scalar = input => {
  const text = sql(input)
  return text ? Number(text.split(/\r?\n/)[0]) : NaN
}
const endpoint = path => `http://127.0.0.1:${port}/api/v1/${path}`
const day = n => new Date(Date.now() + (8 + 24 * n) * 3600000).toISOString().slice(0, 10)

async function api(path, token, body, key, method) {
  const response = await fetch(endpoint(path), {
    method: method || (body ? 'POST' : 'GET'), redirect: 'error', signal: AbortSignal.timeout(30000),
    headers: {
      ...(token && { Authorization: 'Bearer ' + token }),
      ...(body && { 'Content-Type': 'application/json', 'Idempotency-Key': key || randomUUID() })
    },
    body: body && JSON.stringify(body)
  })
  const text = await response.text()
  let json
  try { json = JSON.parse(text) } catch { json = { code: text.slice(0, 100) } }
  return { status: response.status, code: json.code, message: json.message, data: json.data, requestId: json.requestId }
}

async function ok(path, token, body, key, method) {
  const result = await api(path, token, body, key, method)
  assert.ok(result.status >= 200 && result.status < 300 && result.code === 'OK',
    `${path}: HTTP ${result.status} ${result.code}`)
  return result.data
}

async function login(username, password) {
  return (await ok('auth/login', null, { username, password })).accessToken
}

const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=',
  'base64'
)

async function upload(token, name, scope = 'HANDOVER', uploadPath = 'files') {
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', new Blob([TINY_PNG], { type: 'image/png' }), name)
  const response = await fetch(endpoint(uploadPath), {
    method: 'POST', redirect: 'error', headers: { Authorization: 'Bearer ' + token }, body: form
  })
  const result = await response.json()
  assert.equal(response.status, 201, `upload ${name}: HTTP ${response.status} ${result.code}`)
  return result.data.id
}

const outDir = env.T21_OUT || join('server', 'target', 't21-race',
  new Date().toISOString().replace(/[:.]/g, '-'))
mkdirSync(outDir, { recursive: true })
const evidence = {
  schema: 'driveflow-t21-self-return-review-race-v1',
  testedCommit: execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim(),
  startedAt: new Date().toISOString(),
  environment: { database: db, apiPort: port, node: process.version, isolation: 'isolated MySQL + test JVM/API' },
  fixture: '每轮新建 LISTED 车辆与已支付订单；驾照和图片为虚构夹具；订单办理与复核走真实 HTTP，本次只核对并发一致性',
  rounds: []
}

const tag = randomUUID().slice(0, 8)
const reviewerName = 't21reviewer_' + tag
const cleanup = []
let reviewerId = 0

try {
  const driver = await login('driver', env.DEMO_USER_PASSWORD)
  const admin = await login('admin', env.DEMO_ADMIN_PASSWORD)
  const driverId = scalar("SELECT id FROM user_account WHERE username='driver'")
  const adminId = scalar("SELECT id FROM user_account WHERE username='admin'")
  assert.ok(driverId > 0 && adminId > 0, '虚构演示账号未初始化')

  // 第二管理员复制演示管理员的测试密码摘要；只在内存中登录，不输出摘要或令牌。
  sql(`INSERT INTO user_account(username,password_hash,nickname,role,status)
       SELECT '${reviewerName}',password_hash,'T21 concurrent reviewer','ADMIN','ACTIVE'
       FROM user_account WHERE username='admin'`)
  reviewerId = scalar(`SELECT id FROM user_account WHERE username='${reviewerName}'`)
  const reviewer = await login(reviewerName, env.DEMO_ADMIN_PASSWORD)
  assert.notEqual(reviewerId, adminId)
  evidence.reviewers = { adminId, secondAdminId: reviewerId }

  // 给隔离库中的虚构演示用户准备有效驾照夹具，使订单能走到真实付款和交接。
  const hex = randomUUID().replaceAll('-', '').repeat(2)
  sql(`DELETE FROM driver_license WHERE user_id=${driverId};
       DELETE FROM driver_license_submission WHERE user_id=${driverId};`)
  sql(`INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
       VALUES (${driverId},'t21-license-${tag}-front.png','image/png',8,'LICENSE')`)
  const front = scalar(`SELECT id FROM file_asset WHERE storage_key='t21-license-${tag}-front.png'`)
  sql(`INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
       VALUES (${driverId},'t21-license-${tag}-back.png','image/png',8,'LICENSE')`)
  const back = scalar(`SELECT id FROM file_asset WHERE storage_key='t21-license-${tag}-back.png'`)
  sql(`INSERT INTO driver_license_submission(user_id,verified_name,id_number_hmac,id_number_masked,
         license_no_hmac,license_no_masked,license_class,valid_from,valid_until,front_file_id,back_file_id,
         status,reviewed_by,reviewed_at)
       VALUES (${driverId},'T21 TEST USER','${hex}','T21****001','${hex}','T21****001','C1',
         DATE_SUB(CURDATE(),INTERVAL 30 DAY),DATE_ADD(CURDATE(),INTERVAL 5 YEAR),${front},${back},
         'APPROVED',${adminId},NOW(3))`)
  const submission = scalar(`SELECT MAX(id) FROM driver_license_submission WHERE user_id=${driverId}`)
  sql(`INSERT INTO driver_license(user_id,submission_id,verified_name,id_number_masked,id_number_hmac,
         license_no_masked,license_no_hmac,license_class,valid_from,valid_until,deposit_free_eligible,
         verified_by,verified_at)
       SELECT user_id,id,verified_name,id_number_masked,id_number_hmac,license_no_masked,license_no_hmac,
         license_class,valid_from,valid_until,0,${adminId},NOW(3)
       FROM driver_license_submission WHERE id=${submission}`)

  const capability = await ok('stores/1/self-service', driver)
  cleanup.push(async () => {
    await ok('admin/stores/1/self-service', admin,
      { selfCheckout: capability.selfCheckout, selfReturn: capability.selfReturn }, randomUUID(), 'PATCH')
  })
  await ok('admin/stores/1/self-service', admin,
    { selfCheckout: capability.selfCheckout, selfReturn: true }, randomUUID(), 'PATCH')

  for (let round = 1; round <= 3; round++) {
    const plate = `T21${tag.toUpperCase().slice(0, 8)}R${round}`
    sql(`INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status,home_store_id,
           current_store_id,energy,gearbox,luggage_l)
         VALUES ('${plate}','T21 Fixture','Self Return Review','SUV',5,300,'LISTED',1,1,'PETROL','AUTO',0)`)
    const car = scalar(`SELECT id FROM vehicle WHERE plate_no='${plate}'`)
    const booking = {
      vehicleId: String(car), pickupStoreId: 1, returnStoreId: 1,
      startAt: `${day(1)}T10:00:00+08:00`, endAt: `${day(1)}T15:00:00+08:00`
    }
    const quote = await ok('quotes', driver, booking)
    const order = await ok('orders', driver, { ...booking, quoteFingerprint: quote.quoteFingerprint })
    await ok(`admin/orders/${order.id}/decision`, admin, { decision: 'APPROVE' })
    await ok(`orders/${order.id}/payments`, driver, { kind: 'INITIAL', orderVersion: order.orderVersion })

    // 让已经批准的订单进入可办理取车的当前窗口；只移动测试夹具的时间，不绕过订单服务。
    sql(`SET time_zone='+00:00';
         UPDATE rental_order SET start_date=DATE(CONVERT_TZ(UTC_TIMESTAMP(3),'+00:00','+08:00')),
           end_date=DATE(CONVERT_TZ(DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 3 HOUR),'+00:00','+08:00')),
           start_at=DATE_SUB(UTC_TIMESTAMP(3),INTERVAL 30 MINUTE),
           end_at=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 3 HOUR)
         WHERE id=${order.id}`)
    const outPhoto = await upload(admin, `t21-out-${round}.png`)
    await ok(`admin/orders/${order.id}/checkout`, admin,
      { mileageKm: 100, condition: 'T21 夹具出车', photoIds: [outPhoto], maintenance: false, energyLevel: '80%' })
    const selfPhoto = await upload(driver, `t21-self-${round}.png`, 'HANDOVER', 'me/files')
    const detail = await ok(`orders/${order.id}`, driver)
    const submitted = await ok(`orders/${order.id}/self-return`, driver, {
      mileageKm: 200, energyLevel: '60%', condition: 'T21 自助还车夹具', parkingSpot: `B2-${round}`,
      photoIds: [selfPhoto], orderVersion: detail.orderVersion
    })
    assert.equal(submitted.status, 'PENDING_REVIEW')

    // 两个独立管理员会话、两个不同幂等键、同时发起同一提交的通过操作。
    const path = `admin/orders/${order.id}/self-returns/${submitted.id}/decision`
    const decisions = await Promise.all([
      api(path, admin, { decision: 'APPROVE', maintenance: false }, randomUUID()),
      api(path, reviewer, { decision: 'APPROVE', maintenance: false }, randomUUID())
    ])
    const outcomes = decisions.map(result => `${result.status}:${result.code}`).sort()
    assert.deepEqual(outcomes, ['200:OK', '409:INVALID_STATE'])

    const snapshot = {
      orderStatus: rows(`SELECT status FROM rental_order WHERE id=${order.id}`)[0][0],
      submissionStatus: rows(`SELECT status FROM self_handover WHERE id=${submitted.id}`)[0][0],
      reviewerId: scalar(`SELECT reviewer_id FROM self_handover WHERE id=${submitted.id}`),
      handoverOut: scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${order.id} AND kind='OUT'`),
      handoverIn: scalar(`SELECT COUNT(*) FROM handover WHERE order_id=${order.id} AND kind='IN'`),
      approveEvents: scalar(`SELECT COUNT(*) FROM order_event WHERE order_id=${order.id} AND action='SELF_RETURN_APPROVE'`),
      userNotifications: scalar(`SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
        WHERE e.order_id=${order.id} AND e.action='SELF_RETURN_APPROVE' AND n.recipient_id=${driverId}`),
      frozenBills: scalar(`SELECT COUNT(*) FROM rental_order WHERE id=${order.id} AND bill_no IS NOT NULL
        AND bill_frozen_at IS NOT NULL AND final_bill_snapshot IS NOT NULL`),
      settlements: scalar(`SELECT COUNT(*) FROM settlement WHERE order_id=${order.id}`),
      transfers: scalar(`SELECT COUNT(*) FROM vehicle_transfer WHERE vehicle_id=${car}`),
      vehicleStore: scalar(`SELECT current_store_id FROM vehicle WHERE id=${car}`),
      vehicleStatus: rows(`SELECT status FROM vehicle WHERE id=${car}`)[0][0],
      decisionIdempotencyRecords: scalar(`SELECT COUNT(*) FROM idempotency_record WHERE route='POST /${path}'`)
    }
    assert.deepEqual(snapshot, {
      orderStatus: 'RETURNED', submissionStatus: 'APPROVED', reviewerId: snapshot.reviewerId,
      handoverOut: 1, handoverIn: 1, approveEvents: 1, userNotifications: 1, frozenBills: 1,
      settlements: 0, transfers: 0, vehicleStore: 1, vehicleStatus: 'LISTED', decisionIdempotencyRecords: 1
    })
    assert.ok([adminId, reviewerId].includes(snapshot.reviewerId), '胜者必须是两个独立管理员之一')

    const record = {
      round, orderId: Number(order.id), submissionId: Number(submitted.id),
      responses: decisions.map((result, index) => ({
        actorId: index === 0 ? adminId : reviewerId,
        http: result.status, code: result.code, dataStatus: result.data?.status,
        requestId: result.requestId
      })),
      oneHostWon: true, database: snapshot
    }
    evidence.rounds.push(record)
    console.log(`round ${round}: ${outcomes.join(' / ')}; IN handover=1, approve event=1, frozen bill=1, settlement=0`)
  }

  evidence.finishedAt = new Date().toISOString()
  evidence.verdict = 'passed'
  writeFileSync(join(outDir, 'summary.json'), JSON.stringify(evidence, null, 2) + '\n')
  console.log(`PASS: 3 rounds at ${outDir}`)
} catch (error) {
  evidence.finishedAt = new Date().toISOString()
  evidence.verdict = 'failed'
  evidence.failure = String(error?.message || error)
  writeFileSync(join(outDir, 'summary.json'), JSON.stringify(evidence, null, 2) + '\n')
  throw error
} finally {
  for (const step of cleanup.reverse()) {
    try { await step() } catch (error) { console.error('cleanup failed: ' + error.message) }
  }
}
