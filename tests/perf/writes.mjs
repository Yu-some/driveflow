import assert from 'node:assert/strict'
import { setTimeout as sleep } from 'node:timers/promises'
import { api, counts, dates, login, sql } from './lab.mjs'
import { environment, out, save, seconds, smoke, summarize, warm } from './measure.mjs'

const [label,load,round]=process.argv.slice(2)
const clients=Number(load), booking=label==='book'
assert.ok((booking && [50,100].includes(clients)) || (['APPROVE','REJECT'].includes(label) && clients===50))
assert.match(round,/^[123]$/)
const name=[label,clients,round].join('-')
const interval=smoke?1:2, waves=(warm+seconds)/interval
const n=waves*clients
const before=counts()
console.log(out,name,before)
assert.deepEqual([before.users,before.cars,before.history],[10000,1000,100000])
assert.equal(before.orders,100001+before.tasks)
assert.equal(before.tasks,booking?0:n)
save('environment',{...environment(),name,interval,waves,before})

async function parallel(size, action) {
  const results=[]
  for(let i=0;i<size;i+=10) {
    results.push(...await Promise.all(Array.from({length:Math.min(10,size-i)},(_,j)=>action(i+j))))
  }
  return results
}
const users=await parallel(clients,i=>login((booking?'perfuser':'perfadmin')+i,!booking))
const initial=Number(sql('SELECT MAX(id) FROM rental_order'))
assert.ok(Number.isSafeInteger(initial))
let inputs
if(booking) {
  // 在计时前准备独立日期、真实报价。每名用户使用同一辆车的相邻时段。
  inputs=await parallel(n,async k=>{
    const i=k%clients, dates7=dates(1001+i,30+7*Math.floor(k/clients))
    const quote=await api('quotes',users[i],dates7)
    assert.equal(quote.total,'1998.00')
    assert.ok(quote.quoteFingerprint)
    return {...dates7,quoteFingerprint:quote.quoteFingerprint}
  })
} else {
  inputs=sql("SELECT id FROM rental_order WHERE status='PENDING' ORDER BY id").split(/\r?\n/)
  assert.equal(inputs.length,n)
  assert.ok(inputs.every(id=>/^\d+$/.test(id)))
}

const samples=[],ids=new Set()
const start=performance.now()
for(let wave=0;wave<waves;wave++) {
  const planned=wave*interval*1000
  // 定时器按整数毫秒调度，向下截断会让首批样本提前进入预热窗口。
  const deadline=start+planned
  while(performance.now()<deadline) await sleep(Math.ceil(deadline-performance.now()))
  // 本轮若赶不上节拍，不能用较低的实际并发冒充完整负载。
  assert.ok(performance.now()-start<planned+interval*1000,'wave late')
  await Promise.all(users.map(async(token,i)=>{
    const input=inputs[wave*clients+i]
    const path=booking?'orders':'admin/orders/'+input+'/decision'
    const body=booking?input:{decision:label,reason:'fixture'}
    const at=performance.now()
    const row={label,wave,i,at:at-start}
    try {
      const order=await api(path,token,body)
      row.ms=performance.now()-at
      assert.equal(order.status,booking?'PENDING':label==='APPROVE'?'APPROVED':'REJECTED')
      assert.ok(/^\d+$/.test(order.id) && !ids.has(order.id))
      if(booking) {
        assert.equal(order.vehicleId,input.vehicleId)
        assert.equal(order.startDate,input.startDate)
        assert.equal(order.total,'1998.00')
      } else assert.equal(order.id,input)
      ids.add(order.id)
    }catch(e){
      row.ms ??=performance.now()-at
      row.technical=/^HTTP 5/.test(e.message) || ['TimeoutError','TypeError','AbortError'].includes(e.name)
      row.error=/^HTTP \d+/.test(e.message)?e.message.slice(0,60):e.name
    }
    samples.push(row)
  }))
}
await sleep(Math.max(0,start+(warm+seconds)*1000-performance.now()))
save(name+'-samples',samples)
const measured=samples.filter(r=>r.at>=warm*1000 && r.at<(warm+seconds)*1000)
const result=summarize(label,measured,seconds)
const after=counts()
const expected=booking?'PENDING':label==='APPROVE'?'APPROVED':'REJECTED'
const ledger=sql(`SELECT o.id FROM rental_order o WHERE o.status='${expected}'
  AND o.id>${booking?initial:Number(inputs[0])-1}
  AND (SELECT COUNT(*) FROM ACT_RU_TASK WHERE PROC_INST_ID_=o.process_id)=${booking?1:0}
  AND (SELECT COUNT(*) FROM order_event WHERE order_id=o.id AND action='${booking?'SUBMIT':label}')=1
  AND (SELECT COUNT(*) FROM notification m JOIN order_event e ON e.id=m.event_id
    WHERE e.order_id=o.id AND m.recipient_id=o.user_id)=${booking?0:1}`)
const verified=new Set(ledger?ledger.split(/\r?\n/):[])
const matches=ids.size===verified.size && [...ids].every(id=>verified.has(id))
const pass=result.pass && matches && ids.size===n && measured.length===clients*seconds/interval
  && after.orders-before.orders===(booking?n:0) && after.tasks-before.tasks===(booking?n:-n)
  && after.events-before.events===n
const report={name,smoke,interval,waves,before,after,result,verified:verified.size,matches,pass}
save(name,report)
console.log(report)
assert.ok(pass,'check report and database')
