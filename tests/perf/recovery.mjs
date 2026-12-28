import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { once } from 'node:events'
import { openSync, closeSync, mkdirSync } from 'node:fs'
import { join } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { api, book, counts, dates, db, login, sql } from './lab.mjs'
import { environment, out, save } from './measure.mjs'

// 只重启本脚本启动的前台进程。应用必须独占本机端口和专用快照。
let child
function start() {
  const log=openSync(join(out,'jar.log'),'a')
  try {
    child=spawn('java',['-Xmx1536m','-jar','server/target/driveflow.jar'],{
      windowsHide:true,stdio:['ignore',log,log],
      env:{...process.env,DB_HOST:'127.0.0.1',DB_NAME:db,DEMO_ENABLED:'true',
        SERVER_ADDRESS:'127.0.0.1',SERVER_PORT:process.env.PERF_PORT||'18239'}
    })
  } finally { closeSync(log) }
}
async function stop() {
  if(child && child.exitCode===null && !child.signalCode) {
    const exited=once(child,'exit')
    child.kill()
    await exited
  }
}
function snapshot(id) {
  const hash=createHash('sha256')
  // 逐行读取业务记录，输出只含行数和整体摘要。
  for(const table of ['rental_order','order_event','handover','settlement','notification']) {
    let cursor=0
    while(true) {
      const rows=sql('SELECT * FROM '+table+' WHERE id>'+cursor+' ORDER BY id LIMIT 10000')
      if(!rows) break
      hash.update(rows+'\n')
      cursor=Number(rows.slice(rows.lastIndexOf('\n')+1).split('\t',1)[0])
      assert.ok(Number.isSafeInteger(cursor) && cursor>0)
    }
  }
  const active=sql(`SELECT o.order_no,o.process_id,t.ID_ FROM rental_order o
    JOIN ACT_RU_TASK t ON t.PROC_INST_ID_=o.process_id JOIN ACT_RU_EXECUTION x ON x.ID_=o.process_id
    WHERE o.id=${id} AND o.status='PENDING' AND t.TASK_DEF_KEY_='review'`).split('\t')
  assert.equal(active.length,3)
  assert.ok(active.every(v=>v && !v.includes('\n')))
  return {counts:counts(),digest:hash.digest('hex'),active}
}
async function waitForOrder(order,token,t0) {
  const attempts=[]
  for(let i=0;i<=60;i++){
    await sleep(Math.max(0,t0+i*1000-performance.now()))
    const elapsed=()=>Math.round(performance.now()-t0)
    assert.equal(child.exitCode,null,'JAR exited early')
    const attempt={at:elapsed()}
    attempts.push(attempt)
    try {
      const d=await api('orders/'+order.id,token,null,950)
      if(d.id===order.id && d.orderNo===order.orderNo && d.status==='PENDING' && d.total===order.total) {
        return {elapsedMs:elapsed(),attempts}
      }
      attempt.error='unexpected order'
    }catch(e){attempt.error=e.name}
  }
  save('failed-polls',attempts)
  throw Error('order not restored within 60 seconds')
}

mkdirSync(out,{recursive:true})
console.log(out)
assert.equal(counts().history,100000)
try {
  start()
  let user
  for(let i=0;i<90 && !user;i++) {
    await sleep(1000)
    assert.equal(child.exitCode,null,'check jar.log')
    try { user=await login('perfuser0') } catch { /* warm startup */ }
  }
  assert.ok(user)
  const admin=await login('perfadmin0',true)
  const order=await book(user,dates(1001,30))
  const before=snapshot(order.id)
  assert.equal(before.active[0],order.orderNo)
  const started=new Date().toISOString(),t0=performance.now()
  await stop()
  start()
  const recovery=await waitForOrder(order,user,t0)
  const restored=new Date().toISOString()
  const after=snapshot(order.id)
  assert.deepEqual(after,before)
  const path='admin/orders/'+order.id+'/decision'
  assert.equal((await api(path,admin,{decision:'APPROVE'})).status,'APPROVED')
  await assert.rejects(api(path,admin,{decision:'APPROVE'}),/409 INVALID_STATE/)
  const check=sql(`SELECT status,
    (SELECT COUNT(*) FROM ACT_RU_TASK WHERE PROC_INST_ID_=o.process_id),
    (SELECT COUNT(*) FROM order_event WHERE order_id=o.id AND action IN ('APPROVE','REJECT')),
    (SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id
      WHERE e.order_id=o.id AND e.action='APPROVE' AND n.recipient_id=o.user_id)
    FROM rental_order o WHERE id=${order.id}`)
  assert.equal(check,'APPROVED\t0\t1\t1')
  const report={...environment(),started,restored,...recovery,before,after,check,pass:recovery.elapsedMs<=60000}
  save('P05',report)
  console.log('P05',report.elapsedMs,'ms',check)
  assert.ok(report.pass)
} finally { await stop() }
