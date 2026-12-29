import assert from 'node:assert/strict'
import { api, counts, dates, day, login, seed, sql } from './lab.mjs'
import { environment, measure, out, rounds, save, smoke } from './measure.mjs'

const mode=process.argv[2]
assert.ok(['P01','P03','P04','orders'].includes(mode))
const sizes=mode==='P03'?[1000,10000,100000]:[100000]
console.log(out)
save('environment',environment())
const results=[]
for(const size of sizes) {
  const before=await seed(size)
  save('snapshot-'+size,before)
  const owners=sql(`SELECT user_id,COUNT(*),MIN(IF(status='SETTLED',id,NULL)),
    GROUP_CONCAT(id ORDER BY created_at DESC,id DESC)
    FROM rental_order WHERE user_id BETWEEN 10001 AND 10100 GROUP BY user_id ORDER BY user_id`)
    .split(/\r?\n/).map(line=>line.split('\t'))
  assert.equal(owners.length,100)
  const dates7=dates(101,10)
  const path={
    vehicles:'vehicles?category=SUV&minPrice=250&maxPrice=350&startDate='+day(2)+'&endDate='+day(9),
    calendar:'vehicles/101/calendar?startDate='+day(0)+'&endDate='+day(30),
    quotes:'quotes',orders:'orders?page=1&size=20'
  }
  const checks={
    vehicles:d=>d.total===497 && d.items.length===20 && d.items.every(v=>v.category==='SUV' && v.id!=='101' && Number(v.dailyPrice)===300),
    calendar:d=>d.length===30 && d.every((x,k)=>x.date===day(k) && x.available===(k<2 || k>=9)),
    quotes:d=>d.total==='1998.00' && d.subtotal==='2220.00' && d.discount==='222.00' &&
      d.dailyAmounts.length===7 && d.dailyAmounts.every((x,k)=>x===([0,6].includes(new Date(day(10+k)).getUTCDay())?'360.00':'300.00')),
    orders:(d,i)=>d.total===Number(owners[i][1]) && d.items.length>0 &&
      d.items.map(o=>o.id).join()===owners[i][3].split(',').slice(0,20).join(),
    events:d=>d.map(e=>e.action).join()==='SUBMIT,APPROVE,CHECKOUT,RETURN,SETTLE' && d.every((e,k)=>e.seq===k+1)
  }
  for(const clients of ['P01','orders'].includes(mode)?[50,100]:[100]) {
    for(let round=1;round<=rounds;round++) {
      const name=[mode,size,clients,round].join('-')
      const tokens=[],logins=[]
      for(let k=0;k<clients;k+=5) {
        tokens.push(...await Promise.all(Array.from({length:5},async (_,offset)=>{
          const i=k+offset, t=performance.now()
          const token=await login('perfuser'+i)
          logins.push(performance.now()-t)
          assert.equal((await api('me',token)).id,owners[i][0])
          return token
        })))
      }
      assert.equal(new Set(tokens).size,clients)
      save(name+'-login-ms',logins)
      const request=(i,turn,label)=>({
        send:()=>api(label==='events'?'orders/'+owners[i][2]+'/events':path[label],tokens[i],label==='quotes'?dates7:null),
        check:d=>assert.ok(checks[label](d,i),label+' invalid response')
      })
      const labels=mode==='P03'?['vehicles','calendar','orders','events']:
        ['P01','P04'].includes(mode)?['vehicles','calendar','quotes','orders']:['orders']
      for(const label of labels) {
        const op=request(0,0,label)
        op.check(await op.send())
      }
      const rows=[]
      if(mode==='P01') {
        for(const label of labels) {
          rows.push(...await measure(name+'-'+label,clients,[label],request))
          assert.deepEqual(counts(),before,'snapshot changed')
        }
      } else {
        rows.push(...await measure(name,clients,labels,request,mode==='P04'?250:0))
      }
      assert.deepEqual(counts(),before,'snapshot changed')
      results.push({name,rows})
      save('summary',results)
      if(rows.some(r=>!r.pass)) process.exitCode=1
    }
  }
}
console.log(smoke?'Smoke only':mode+' complete')
