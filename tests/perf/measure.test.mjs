import test from 'node:test'
import assert from 'node:assert/strict'
import { summarize } from './measure.mjs'

test('P90 按升序取第 ceil(0.9*n) 个成功样本，失败请求只计入总 TPS',()=>{
  const good=[510,9,3,6,1,2,4,5,8,7].map(ms=>({ms}))
  const samples=[...good,{ms:2000,error:'HTTP 500',technical:true},{ms:1,error:'HTTP 409'}]
  assert.deepEqual(summarize('orders',samples,2),{
    label:'orders',n:12,success:10,mean:55.5,p90:9,tps:6,successTps:5,
    technical:1,business:1,errorPct:8.333,limit:500,pass:false
  })
})

test('空样本、没有成功、超过 P90 上限和恰好 1% 技术错误均不能通过',()=>{
  const fail={error:'TimeoutError',technical:true}
  const rows=Array(99).fill({ms:500})
  assert.equal(summarize('orders',[],120).pass,false)
  assert.equal(summarize('orders',[fail],120).pass,false)
  assert.equal(summarize('orders',[{ms:500.01}],120).pass,false)
  assert.equal(summarize('orders',[...rows,fail],120).pass,false)
  assert.equal(summarize('orders',[...rows,rows[0],fail],120).pass,true)
  assert.equal(summarize('orders',[...rows,rows[0],{error:'HTTP 409'}],120).pass,false)
})
