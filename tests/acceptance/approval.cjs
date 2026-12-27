// 使用全新的演示库。仅访问本机服务，测试数据保留供人工核对。
const { chromium } = require('playwright')
const assert = require('node:assert/strict')
const { randomUUID } = require('node:crypto')
const { join } = require('node:path')
const env = process.env
const origin = 'http://127.0.0.1:' + Number(env.UI_PORT || 15178)
const output = env.UI_OUT || 'server/target/shots'
const button = (page,name) => page.getByRole('button',{name,exact:true}).first().click()

async function post(path, body, token) {
  const response = await fetch(origin+'/api/v1/'+path,{
    method:'POST',redirect:'error',headers:{'Content-Type':'application/json','Idempotency-Key':randomUUID(),
      ...(token ? {Authorization:'Bearer '+token} : {})},body:JSON.stringify(body),
  })
  const result = await response.json()
  assert.equal(result.code,'OK',path+' '+result.code)
  return result.data
}
async function login(browser,username) {
  const page = await browser.newPage({viewport:{width:1366,height:890},locale:'zh-CN',timezoneId:'Asia/Shanghai'})
  page.setDefaultTimeout(10000)
  await page.goto(origin+'/login')
  await page.fill('#username',username)
  await page.fill('#password',username === 'admin' ? env.DEMO_ADMIN_PASSWORD : env.DEMO_USER_PASSWORD)
  await page.click('button[type=submit]')
  await page.waitForSelector('nav')
  return page
}
const shot = (page,name) => page.screenshot({path:join(output,name+'.png'),fullPage:true})
const day = n => new Date(Date.now()+(8+n*24)*3600000).toISOString().slice(0,10)

async function run(browser) {
  const { accessToken } = await post('auth/login',{username:'driver',password:env.DEMO_USER_PASSWORD})
  const user = await login(browser,'driver')
  await button(user,'站内消息')
  await user.getByRole('heading',{name:'站内消息'}).waitFor()
  const orders = []
  const start = Number(env.START_DAY || 1)
  for (const [index,name] of ['approve','reject','reconnect','cancel'].entries()) {
    const from = start + index*7
    const dates = {vehicleId:'101', startDate:day(from), endDate:day(from+7)}
    const { quoteFingerprint } = await post('quotes',dates,accessToken)
    const order = await post('orders',{...dates,quoteFingerprint},accessToken)
    const admin = await login(browser,'admin')
    const open = async () => {
      await admin.locator('tbody tr').filter({hasText:order.orderNo}).getByText('办理').click()
      await admin.locator('.steps').waitFor()
    }
    await open()
    assert.equal(await admin.locator('.steps .current b').innerText(),'管理员审批')
    assert.equal(await admin.locator('.steps .done').count(),1)
    if (!index) {
      await shot(admin,'pending')
      await admin.setViewportSize({width:390,height:844})
      assert.ok(await admin.evaluate(()=>document.documentElement.scrollWidth <= innerWidth))
      await shot(admin,'mobile')
      await admin.setViewportSize({width:1366,height:890})
      await button(admin,'审批轨迹')
      await admin.locator('.approval .current').first().waitFor()
      assert.equal(await admin.locator('.approval g.done').count(),1)
      await button(admin,'关闭')
    }
    const offline = name === 'reconnect'
    const approve = name === 'approve'
    const cancel = name === 'cancel'
    const result = cancel ? '取消预约' : approve ? '通过' : '拒绝'
    const opinion = cancel ? '行程调整' : approve ? '资料已核对' : '请补充驾驶证有效期'
    await button(admin,approve ? '审核通过' : result)
    await admin.fill('textarea',opinion)
    await user.bringToFront()
    if (offline) await user.context().setOffline(true)
    const item = user.locator('article').filter({hasText:order.orderNo})
    let t = Date.now()
    await button(admin,'确认'+result)
    if (offline) {
      await user.locator('[role=alert]').waitFor()
      assert.equal(await item.count(),0)
      t = Date.now()
      await user.context().setOffline(false)
    }
    await item.first().waitFor()
    const elapsed = Date.now()-t
    console.log(name,elapsed,'ms',offline ? 'from reconnect' : 'from click')
    assert.ok(elapsed<=10000)
    assert.ok((await item.innerText()).includes(approve ? '已通过' : opinion))
    if (approve) assert.ok(!(await item.innerText()).includes(opinion))
    orders.push(item)
    await open()
    assert.equal(await admin.locator('.steps .done').count(),approve ? 2 : 1)
    assert.equal(await admin.locator(approve ? '.steps .current b' : '.steps .stopped b').innerText(),
      approve ? '取车' : cancel ? '已取消' : '已拒绝')
    await shot(admin,name)
    await button(admin,'审批轨迹')
    await admin.locator(cancel ? '.approval g.stopped' :
      '.approval [data-node="'+(approve?'approve':'reject')+'"].done').waitFor()
    assert.equal(await admin.locator('.approval g.done').count(),cancel ? 1 : 4)
    assert.ok((await admin.locator('.approval').innerText()).includes(opinion))
    await shot(admin,name+'-flow')
    await admin.context().close()
    if (offline) await shot(user,'inbox')
  }
  await user.waitForResponse(r => r.url().includes('/messages?') && r.ok())
  for (const item of orders) assert.equal(await item.count(),1)
  console.log('PASS 4 unique messages after next poll')
}
;(async()=>{
  const browser = await chromium.launch({channel:'chrome',headless:true})
  try { await run(browser) } finally { await browser.close() }
})().catch(e=>{console.error(e.message);process.exitCode=1})
