import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'

const env = process.env
export const db = 'driveflow_perf_a'
assert.equal(env.DB_NAME, db, 'Use a separate driveflow_perf_a instance')
assert.ok(env.DB_PASSWORD && env.DEMO_USER_PASSWORD && env.DEMO_ADMIN_PASSWORD)
const port = Number(env.PERF_PORT || 18239)
export const day = n => new Date(Date.now() + (8 + 24*n)*3600000).toISOString().slice(0,10)
export const dates = (id, n) => ({vehicleId:String(id), startDate:day(n), endDate:day(n+7)})
export function sql(input) {
  return execFileSync(env.MYSQL || 'mysql', ['--no-defaults','--default-character-set=utf8mb4','--protocol=TCP','-h','127.0.0.1',
    '-P',String(Number(env.DB_PORT)), '-u',env.DB_USER || 'driveflow','-N','-B',db], {
    input, encoding:'utf8', maxBuffer:32*1024*1024, env:{...env, MYSQL_PWD:env.DB_PASSWORD}
  }).trim()
}

export async function api(path, token, body, timeout=15000) {
  const response = await fetch('http://127.0.0.1:'+port+'/api/v1/'+path, {
    method:body?'POST':'GET', redirect:'error', signal:AbortSignal.timeout(timeout),
    headers:{...(token && {Authorization:'Bearer '+token}),
      ...(body && {'Content-Type':'application/json','Idempotency-Key':randomUUID()})},
    body:body && JSON.stringify(body)
  })
  const raw = await response.text()
  if (response.status>=500) throw new Error('HTTP '+response.status)
  const result = JSON.parse(raw)
  assert.ok(response.ok && result.code==='OK', 'HTTP '+response.status+' '+result.code)
  return result.data
}

export async function login(username, admin=false) {
  const session = await api('auth/login',null,{username,password:admin?env.DEMO_ADMIN_PASSWORD:env.DEMO_USER_PASSWORD})
  assert.ok(session.accessToken && session.user.username===username && session.user.role===(admin?'ADMIN':'USER'))
  return session.accessToken
}

export async function uploadHandoverPhoto(token, owner = false) {
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=', 'base64')
  const body = new FormData()
  body.append('scope', 'HANDOVER')
  body.append('file', new Blob([png], { type: 'image/png' }), 'performance-fixture.png')
  const response = await fetch(`http://127.0.0.1:${port}/api/v1/${owner ? 'me/' : ''}files`, {
    method: 'POST', headers: { Authorization: 'Bearer ' + token }, body, signal: AbortSignal.timeout(15000)
  })
  const result = await response.json()
  assert.equal(response.status, 201, 'Upload handover fixture: ' + result.code)
  return String(result.data.id)
}

export async function book(token, input) {
  const {quoteFingerprint} = await api('quotes',token,input)
  const order = await api('orders',token,{...input,quoteFingerprint})
  assert.ok(order.status==='PENDING' && /^\d+$/.test(order.id))
  return order
}

export function counts() {
  const values = sql(`SELECT (SELECT COUNT(*) FROM user_account WHERE role='USER'),
    (SELECT COUNT(*) FROM vehicle),(SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'HIST%'),
    (SELECT COUNT(*) FROM order_event),(SELECT COUNT(*) FROM handover),(SELECT COUNT(*) FROM settlement),
    (SELECT COUNT(*) FROM ACT_RU_TASK),(SELECT COUNT(*) FROM rental_order)`)
  return Object.fromEntries(['users','cars','history','events','handover','paid','tasks','orders']
    .map((key,i)=>[key,Number(values.split('\t')[i])]))
}

export async function seed(size) {
  assert.ok([1000,10000,100000].includes(size))
  const before=counts()
  assert.equal(before.orders,before.history+(before.history?1:0),'Use a clean snapshot')
  assert.ok(before.history<=size && [0,1000,10000,100000].includes(before.history))
  if (!before.history) {
    assert.deepEqual([before.users,before.cars],[1,7])
    assert.equal(sql("SELECT COUNT(*) FROM user_account WHERE username IN ('driver','admin')"),'2')
  }
  const monday=day(-((new Date(day(0)).getUTCDay()+6)%7))
  if (before.history<size) {
    sql("SET @size="+size+"; SET @monday='"+monday+"';\n"+readFileSync(new URL('./history.sql',import.meta.url),'utf8'))
    if (!before.history) {
      // 在日历中留一段真实的占用，历史单不伪造运行中的 Flowable 任务。
      const order=await book(await login('perfuser0'),dates(101,2))
      await api('admin/orders/'+order.id+'/decision',await login('admin',true),{decision:'APPROVE'})
    }
  }
  const c=counts()
  assert.deepEqual([c.users,c.cars,c.history,c.orders,c.tasks],[10000,1000,size,size+1,0])
  assert.equal(c.handover,2*c.paid)
  assert.equal(c.events,2*c.orders+3*c.paid)
  console.log('snapshot',c)
  return c
}
