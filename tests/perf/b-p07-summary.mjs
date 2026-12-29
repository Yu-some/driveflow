// P07 汇总：跳过前 30 秒，统计 120 秒，按 NFR26/27/28/10 阈值判定。
// 复用同目录 summary.mjs 的统计口径，避免与组内其他实验不一致。
const file = process.argv[2]
if (!file) {
  console.error('用法: node b-p07-summary.mjs <p07-result.jtl>')
  process.exit(2)
}
const { summarize } = await import(new URL('./summary.mjs', import.meta.url))

const limits = {
  stores: 300, 'vehicles-city': 500, 'vehicles-cross': 500, calendar: 500,
  'quotes-same': 300, 'quotes-city': 300, 'quotes-cross': 300
}
const rows = summarize(file, true)
let failed = 0
for (const r of rows) {
  const limit = limits[r.label] ?? 0
  const pass = r.p90 <= limit && r.errorPct < 1
  if (!pass) failed++
  console.log(`${r.label.padEnd(16)} n=${String(r.n).padStart(6)} p90=${String(r.p90).padStart(5)}ms `
    + `mean=${String(r.mean).padStart(7)}ms tps=${String(r.tps).padStart(7)} err=${r.errorPct}% `
    + `${pass ? 'PASS' : 'FAIL'} 阈值 ${limit}ms`)
}
console.log(failed ? `\n${failed} 项未达标` : '\n全部达标')
process.exit(failed ? 1 : 0)
