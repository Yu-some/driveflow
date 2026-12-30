import { setTimeout as sleep } from 'node:timers/promises'
import { mkdirSync, writeFileSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { cpus, totalmem } from 'node:os'
import { join } from 'node:path'

const limits = {vehicles:500, calendar:500, quotes:300, orders:500, events:500,
  book:1000, APPROVE:1000, REJECT:1000, login:1000}

export function summarize(label, samples, seconds, limit=limits[label]) {
  const good=samples.filter(s=>!s.error).map(s=>s.ms).sort((a,b)=>a-b)
  const n=samples.length, success=good.length
  const technical=samples.filter(s=>s.technical).length
  const business=n-success-technical
  const p90=good[Math.ceil(.9*success)-1] ?? null
  const round=x=>Number(x.toFixed(3))
  return {label,n,success,mean:success?round(good.reduce((s,x)=>s+x,0)/success):null,
    p90:success?round(p90):null,tps:round(n/seconds),successTps:round(success/seconds),
    technical,business,errorPct:n?round(100*technical/n):null,limit,
    pass:success>0 && (limit===null || p90<=limit) && technical/n<.01 && business===0}
}

export const smoke=process.argv.includes('--smoke')
export const warm=smoke?1:30, seconds=smoke?4:120, rounds=smoke?1:3
export const out=join(process.env.PERF_OUT || 'server/target/perf',(smoke?'check-':'accept-')+Date.now())
export function save(name, data) {
  mkdirSync(out,{recursive:true})
  writeFileSync(join(out,name+'.json'),JSON.stringify(data,null,2))
}
export function environment() {
  const git=(...args)=>execFileSync('git',args,{encoding:'utf8'}).trim()
  return {commit:git('rev-parse','HEAD'), changes:git('status','--short'),node:process.version,
    cpu:cpus()[0].model, memoryGiB:Math.round(totalmem()/2**30),time:new Date().toISOString(),smoke,warm,seconds,rounds}
}

// 每名虚拟用户串行发请求。以发出请求的时刻划分预热与采样，等待最后一批响应。
export async function measure(name, clients, labels, request, pause=0, thresholds=limits) {
  const samples=[], start=performance.now(), end=start+(warm+seconds)*1000
  await Promise.all(Array.from({length:clients},async (_,i)=>{
    let turn=0
    while (performance.now()<end) {
      if (pause) await sleep(pause)
      const label=labels[turn%labels.length]
      const op=await request(i,turn++,label)
      const t=performance.now()
      if(t>=end) break
      const row={label,i,at:Math.round(t-start)}
      try {
        const data=await op.send()
        row.ms=performance.now()-t
        op.check(data)
      } catch(e) {
        row.ms ??= performance.now()-t
        row.technical=/^HTTP 5/.test(e.message) || ['TypeError','TimeoutError','AbortError'].includes(e.name)
        row.error=e.message.slice(0,160) || e.name
      }
      if(t-start>=warm*1000) samples.push(row)
      else if(row.error) throw Error(name+' warmup '+label+' '+row.error)
    }
  }))
  const result=labels.map(l=>summarize(l,samples.filter(s=>s.label===l),seconds,thresholds[l]))
  save(name+'-samples',samples)
  console.log(name,new Date().toISOString())
  console.table(result)
  save(name,result)
  return result
}
