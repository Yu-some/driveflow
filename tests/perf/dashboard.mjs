// 合并九轮同步起跑的样本，保留响应码，按场景与线程数区分标签。
import { readFileSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'

const cwd = resolve(process.argv[2])
const samples = []
let header
for (const n of [50,100,200]) {
  for (const scenario of ['race','replay','decision']) {
    const label = scenario+'-'+n
    const [fields,...rows] = readFileSync(join(cwd,label+'.jtl'),'utf8').trim().split(/\r?\n/)
    header ??= fields
    assert.equal(header,fields)
    assert.equal(rows.length,n)
    for (const line of rows) {
      const parts = line.split(',')
      assert.equal(parts[2],scenario)
      parts[2] = label
      samples.push(parts.join(','))
    }
  }
}
writeFileSync(join(cwd,'all.jtl'),[header,...samples].join('\n')+'\n')
execFileSync(join(process.env.JAVA_HOME,'bin','java'),['-jar',join(process.env.JMETER_HOME,'bin','ApacheJMeter.jar'),
  '-g','all.jtl','-o','dashboard','-j','dashboard.log'],{cwd,stdio:'inherit'})
