import { readFileSync } from 'node:fs'

// JMeter 默认 CSV 结果，仅读取固定列，不保存请求体、响应体或请求头。
export function summarize(file, steady = false) {
  const [header,...lines] = readFileSync(file,'utf8').trim().split(/\r?\n/)
  const keys = header.split(',')
  const groups = new Map()
  const rows = lines.map(line => {
    const fields = line.split(',')
    const get = key => fields[keys.indexOf(key)]
    return {start:+get('timeStamp'), ms:+get('elapsed'), label:get('label'), code:get('responseCode'),
      ok:get('success') === 'true', message:get('responseMessage')}
  })
  const begin = rows.reduce((min,r) => Math.min(min,r.start),Infinity)
  for(const row of rows) {
    if(steady && (row.start < begin+30000 || row.start >= begin+150000)) continue
    if(!groups.has(row.label)) groups.set(row.label,[])
    groups.get(row.label).push(row)
  }
  return [...groups].map(([label,items]) => {
    const times = items.map(r=>r.ms).sort((a,b)=>a-b)
    const n = times.length
    const seconds = steady ? 120 : Math.max(1, Math.max(...items.map(r=>r.start+r.ms))-begin)/1000
    const failed = items.filter(r=>!r.ok).length
    return { label, n, mean:+(times.reduce((a,b)=>a+b,0)/n).toFixed(2), p90:times[Math.ceil(.9*n)-1],
      tps:+(n/seconds).toFixed(2), success:items.filter(r=>r.ok && /^20[01]$/.test(r.code)).length,
      conflicts:items.filter(r=>r.ok && r.code==='409').length, failed,
      serverErrors:items.filter(r=>/^5/.test(r.code)).length, timeouts:items.filter(r=>/timeout/i.test(r.code+r.message)).length,
      errorPct:+(100*failed/n).toFixed(3) }
  })
}
