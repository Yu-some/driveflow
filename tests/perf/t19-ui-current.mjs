import { mkdirSync, writeFileSync } from 'node:fs'
import { setTimeout as sleep } from 'node:timers/promises'

const BASE = process.env.T19_BASE || 'http://127.0.0.1:15179'
const USER_PASS = process.env.DEMO_USER_PASSWORD
const ADMIN_PASS = process.env.DEMO_ADMIN_PASSWORD
const ADMIN_CDP = Number(process.env.T19_ADMIN_CDP || 9222)
const USER_CDP = Number(process.env.T19_USER_CDP || 9223)
const dir = process.env.T19_OUT || 't19-current-output'
mkdirSync(dir, { recursive: true })

function dateOffset(days) {
  const now = new Date(Date.now() + 8 * 3600000 + days * 86400000)
  return now.toISOString().slice(0, 10)
}
const startAt = dateOffset(30) + 'T10:00:00+08:00'
const endAt = dateOffset(34) + 'T10:00:00+08:00'

class Page {
  constructor(port, label) {
    this.port = port
    this.label = label
    this.next = 0
    this.pending = new Map()
    this.exceptions = []
    this.consoleErrors = []
  }
  async connect() {
    const list = await (await fetch(`http://127.0.0.1:${this.port}/json/list`)).json()
    const target = list.find(item => item.type === 'page' && item.url.startsWith(BASE))
      || list.find(item => item.type === 'page')
    if (!target) throw new Error(`${this.label}: no Edge page target`)
    this.ws = new WebSocket(target.webSocketDebuggerUrl)
    await new Promise((resolve, reject) => { this.ws.onopen = resolve; this.ws.onerror = reject })
    this.ws.onmessage = event => {
      const message = JSON.parse(event.data)
      if (message.id && this.pending.has(message.id)) {
        const { resolve, reject } = this.pending.get(message.id)
        this.pending.delete(message.id)
        if (message.error) reject(new Error(JSON.stringify(message.error)))
        else resolve(message.result)
      } else if (message.method === 'Runtime.exceptionThrown') {
        this.exceptions.push(message.params.exceptionDetails.text + ': ' + (message.params.exceptionDetails.exception?.description || ''))
      } else if (message.method === 'Runtime.consoleAPICalled' && message.params.type === 'error') {
        this.consoleErrors.push(message.params.args.map(a => a.value ?? a.description ?? '').join(' '))
      }
    }
    await this.send('Page.enable')
    await this.send('Runtime.enable')
  }
  send(method, params = {}) {
    const id = ++this.next
    this.ws.send(JSON.stringify({ id, method, params }))
    return new Promise((resolve, reject) => this.pending.set(id, { resolve, reject }))
  }
  async eval(expression) {
    const result = await this.send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })
    if (result.exceptionDetails) throw new Error(this.label + ' eval failed: ' + (result.exceptionDetails.exception?.description || result.exceptionDetails.text))
    return result.result.value
  }
  async waitFor(expression, label, timeout = 20000) {
    const start = Date.now()
    let lastError = ''
    while (Date.now() - start < timeout) {
      try {
        if (await this.eval(expression)) return
      } catch (error) { lastError = String(error) }
      await sleep(200)
    }
    throw new Error(`${this.label}: timeout waiting for ${label}; url=${await this.eval('location.href')}; last=${lastError}`)
  }
  async nav(url) {
    await this.send('Page.navigate', { url })
    await this.waitFor(`location.href === ${JSON.stringify(url)} && document.readyState === 'complete'`, 'navigate ' + url)
    await sleep(300)
  }
  async spa(path) {
    await this.eval(`(() => { history.pushState({}, '', ${JSON.stringify(path)}); window.dispatchEvent(new PopStateEvent('popstate')); return location.href; })()`)
    await sleep(300)
  }
  async shot(name) {
    const shot = await this.send('Page.captureScreenshot', { format: 'png' })
    writeFileSync(`${dir}/${name}.png`, Buffer.from(shot.data, 'base64'))
  }
  async login(username, password, prefix) {
    await this.nav(BASE + '/login')
    await this.waitFor("document.querySelector('#username') && document.querySelector('#password')", 'login form')
    const expression = `(() => {
      const set = (sel, value) => { const el = document.querySelector(sel); const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set; setter.call(el, value); el.dispatchEvent(new Event('input', { bubbles: true })); };
      set('#username', ${JSON.stringify(username)}); set('#password', ${JSON.stringify(password)});
      const button = [...document.querySelectorAll('button')].find(item => (item.innerText || '').includes('登 录'));
      if (!button) return 'no login button';
      button.click(); return 'clicked';
    })()`
    const clicked = await this.eval(expression)
    if (clicked !== 'clicked') throw new Error(this.label + ': ' + clicked)
    await this.waitFor(`location.pathname.startsWith(${JSON.stringify(prefix)})`, 'login redirect ' + prefix)
    await sleep(500)
  }
  close() { try { this.ws.close() } catch {} }
}

const admin = new Page(ADMIN_CDP, 'admin')
const user = new Page(USER_CDP, 'user')
const result = { startedAt: new Date().toISOString(), base: BASE, dates: { startAt, endAt, fullDays: 4 }, steps: [], screenshots: [] }
let failed = false
try {
  await admin.connect()
  await user.connect()

  // ---- Admin login and initial pricing page ----
  await admin.login('admin', ADMIN_PASS, '/admin')
  await admin.spa('/admin/pricing')
  await admin.waitFor("document.body.innerText.includes('保障方案') && document.body.innerText.includes('现行规则')", 'admin pricing page')
  const adminState = () => admin.eval(`(() => {
    const h = (t) => [...document.querySelectorAll('h3')].find(x => (x.innerText || '').includes(t));
    const planSec = h('保障方案')?.closest('section');
    const ruleSec = h('现行规则')?.closest('section');
    return {
      url: location.href,
      planRows: planSec ? [...planSec.querySelectorAll('tbody tr')].map(tr => (tr.innerText || '').replace(/\\s+/g, ' ').trim()) : [],
      ruleText: (ruleSec?.innerText || '').replace(/\\n+/g, ' | ').slice(0, 500),
      notice: [...document.querySelectorAll('.note')].map(e => (e.innerText || '').trim()).filter(Boolean).join(' | ').slice(0, 500),
      error: [...document.querySelectorAll('[role=alert],.error')].map(e => (e.innerText || '').trim()).filter(Boolean).join(' | ').slice(0, 500),
    };
  })()`)
  const initialAdmin = await adminState()
  result.steps.push({ step: 'admin-initial', data: initialAdmin })
  await admin.shot('01-admin-initial')

  // ---- User login, book page load and select PREMIUM ----
  await user.login('driver', USER_PASS, '/portal')
  const bookingPath = `/portal/book?vehicleId=101&pickupStoreId=1&returnStoreId=1&startAt=${encodeURIComponent(startAt)}&endAt=${encodeURIComponent(endAt)}`
  const bookingUrl = BASE + bookingPath
  const openBooking = async () => {
    await user.spa('/portal')
    await sleep(400)
    await user.spa(bookingPath)
    await user.waitFor("location.pathname === '/portal/book' && [...document.querySelectorAll('button')].some(x => (x.innerText || '').includes('立即预订'))", 'booking quote ready')
    await sleep(400)
    const opened = await user.eval(`(() => {
      const b = [...document.querySelectorAll('button')].find(x => (x.innerText || '').includes('立即预订'));
      if (!b || b.disabled) return false;
      b.click();
      return true;
    })()`)
    if (!opened) throw new Error('cannot open booking confirmation')
    await sleep(500)
  }
  await openBooking()
  await user.waitFor("document.body.innerText.includes('预计合计') && [...document.querySelectorAll('select')].some(s => [...s.options].some(o => (o.textContent || '').includes('不购买保障')))", 'booking quote loaded')
  const userState = () => user.eval(`(() => {
    const planSelect = [...document.querySelectorAll('select')].find(s => [...s.options].some(o => (o.textContent || '').includes('不购买保障')));
    const form = planSelect?.closest('form');
    const text = (form?.innerText || '').replace(/\\n+/g, ' | ');
    return {
      url: location.href,
      selectedPlan: planSelect?.selectedOptions?.[0]?.textContent?.trim() || '',
      options: planSelect ? [...planSelect.options].map(o => (o.textContent || '').trim()) : [],
      quoteExcerpt: text.slice(0, 1800),
      alert: [...document.querySelectorAll('[role=alert]')].map(e => (e.innerText || '').trim()).filter(Boolean),
    };
  })()`)
  const initialUser = await userState()
  result.steps.push({ step: 'user-initial', data: initialUser })
  await user.shot('02-user-initial')

  const selectPlan = async (label) => {
    const selected = await user.eval(`(() => {
      const sel = [...document.querySelectorAll('select')].find(s => [...s.options].some(o => (o.textContent || '').includes('不购买保障')));
      if (!sel) return 'no plan select';
      const opt = [...sel.options].find(o => (o.textContent || '').includes(${JSON.stringify(label)}));
      if (!opt) return 'no option: ' + label;
      const setter = Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set;
      setter.call(sel, opt.value); sel.dispatchEvent(new Event('change', { bubbles: true }));
      return opt.textContent.trim();
    })()`)
    if (!selected.startsWith(label)) throw new Error('select plan failed: ' + selected + ' for ' + label)
    await user.eval(`(() => { const b = [...document.querySelectorAll('button')].find(x => (x.innerText || '').includes('更新日期与报价') || (x.innerText || '').includes('更新时刻与报价')); if (!b) return 'no refresh'; b.click(); return 'clicked'; })()`)
    await sleep(500)
  }

  await selectPlan('优享保障')
  await user.waitFor("document.body.innerText.includes('预计合计') && document.body.innerText.includes('优享保障')", 'premium quote')
  const premiumQuote = await userState()
  result.steps.push({ step: 'user-premium-quote', data: premiumQuote })
  await user.shot('03-user-premium-quote')

  // ---- Admin publishes a new BASIC version (fee 35) ----
  const publishPlan = await admin.eval(`(() => {
    const h = [...document.querySelectorAll('h3')].find(x => (x.innerText || '').includes('保障方案'));
    const form = h.closest('section').querySelector('form');
    const setInput = (el, value) => { const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set; setter.call(el, value); el.dispatchEvent(new Event('input', { bubbles: true })); };
    const sel = form.querySelector('select');
    const selSetter = Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set;
    selSetter.call(sel, 'BASIC'); sel.dispatchEvent(new Event('change', { bubbles: true }));
    const inputs = [...form.querySelectorAll('input')];
    setInput(inputs[0], '基础保障（预演）');
    setInput(inputs[1], '35');
    setInput(inputs[2], '2000');
    setInput(inputs[3], '车损免赔 2,000 元；UI 预演条款');
    const btn = [...form.querySelectorAll('button')].find(b => (b.innerText || '').includes('发布方案版本'));
    if (!btn) return 'no publish plan button';
    btn.click(); return 'clicked inputs=' + inputs.length;
  })()`)
  if (!publishPlan.startsWith('clicked')) throw new Error('publish plan: ' + publishPlan)
  await admin.waitFor("document.body.innerText.includes('已发布 基础保障（预演）')", 'plan publish notice')
  const afterPublish = await adminState()
  result.steps.push({ step: 'admin-plan-published', data: afterPublish })
  await admin.shot('04-admin-plan-published')

  // ---- User reloads, sees new BASIC 35 and active PREMIUM, then retires PREMIUM ----
  await openBooking()
  await user.waitFor("document.body.innerText.includes('预计合计') && [...document.querySelectorAll('option')].some(o => (o.textContent || '').includes('基础保障（预演）'))", 'user sees new BASIC 35')
  const afterPublishUser = await userState()
  result.steps.push({ step: 'user-after-basic-publish', data: afterPublishUser })
  await user.shot('05-user-after-basic-publish')

  const retirePlan = await admin.eval(`(() => {
    const h = [...document.querySelectorAll('h3')].find(x => (x.innerText || '').includes('保障方案'));
    const sec = h.closest('section');
    const row = [...sec.querySelectorAll('tbody tr')].find(tr => (tr.innerText || '').includes('PREMIUM'));
    if (!row) return 'no PREMIUM row';
    const btn = [...row.querySelectorAll('button')].find(b => (b.innerText || '').includes('停用'));
    if (!btn) return 'no retire button';
    btn.click(); return 'clicked';
  })()`)
  if (retirePlan !== 'clicked') throw new Error('retire plan: ' + retirePlan)
  await admin.waitFor("document.body.innerText.includes('方案版本已停用')", 'plan retire notice')
  const afterRetire = await adminState()
  result.steps.push({ step: 'admin-premium-retired', data: afterRetire })
  await admin.shot('06-admin-premium-retired')

  await openBooking()
  await user.waitFor("document.body.innerText.includes('预计合计') && ![...document.querySelectorAll('option')].some(o => (o.textContent || '').includes('优享保障'))", 'user sees retired PREMIUM removed')
  const afterRetireUser = await userState()
  result.steps.push({ step: 'user-after-premium-retire', data: afterRetireUser })
  await user.shot('07-user-after-premium-retire')

  // ---- Admin changes pricing rule; user submits old quote -> PRICE_CHANGED ----
  const publishRule = await admin.eval(`(() => {
    const h = [...document.querySelectorAll('h3')].find(x => (x.innerText || '').includes('发布新版本'));
    const form = h.closest('form');
    const inputs = [...form.querySelectorAll('input')];
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
    const before = inputs[0].value;
    setter.call(inputs[0], '1.25'); inputs[0].dispatchEvent(new Event('input', { bubbles: true }));
    const btn = [...form.querySelectorAll('button')].find(b => (b.innerText || '').trim() === '发布新版本');
    if (!btn) return 'no publish rule button';
    btn.click(); return 'clicked before=' + before + ' after=' + inputs[0].value + ' inputs=' + inputs.length;
  })()`)
  if (!publishRule.startsWith('clicked')) throw new Error('publish rule: ' + publishRule)
  await admin.waitFor("document.body.innerText.includes('已发布第') && document.body.innerText.includes('版规则')", 'rule publish notice')
  const afterRule = await adminState()
  result.steps.push({ step: 'admin-rule-published', ruleClick: publishRule, data: afterRule })
  await admin.shot('08-admin-rule-published')

  const beforeSubmitUser = await userState()
  result.steps.push({ step: 'user-old-quote-before-submit', data: beforeSubmitUser })
  const submit1 = await user.eval(`(() => { const b = [...document.querySelectorAll('button')].find(x => (x.innerText || '').includes('提交预约')); if (!b) return 'no submit button'; b.click(); return 'clicked'; })()`)
  if (submit1 !== 'clicked') throw new Error('submit1: ' + submit1)
  await user.waitFor("location.pathname.startsWith('/portal/orders') || [...document.querySelectorAll('[role=alert]')].some(e => (e.innerText || '').includes('报价已更新'))", 'first submit result')
  const afterSubmit1 = await userState()
  const navigatedFirst = await user.eval("location.pathname.startsWith('/portal/orders')")
  result.steps.push({ step: 'user-first-submit-result', navigatedFirst, data: afterSubmit1 })
  await user.shot('09-user-price-changed')

  if (!navigatedFirst) {
    const submit2 = await user.eval(`(() => { const b = [...document.querySelectorAll('button')].find(x => (x.innerText || '').includes('提交预约')); if (!b) return 'no submit button after re-confirm'; b.click(); return 'clicked'; })()`)
    if (submit2 !== 'clicked') throw new Error('submit2: ' + submit2)
    await user.waitFor("location.pathname.startsWith('/portal/orders')", 'order created after re-confirm')
    await sleep(800)
  }
  const finalUser = await user.eval("({url: location.href, path: location.pathname, text: document.body.innerText.replace(/\\n+/g, ' | ').slice(0, 1800)})")
  result.steps.push({ step: 'user-order-after-reconfirm', data: finalUser })
  await user.shot('10-user-order-after-reconfirm')
  result.finalUrl = finalUser.url
} catch (error) {
  failed = true
  result.error = String(error)
  try { result.failureState = { adminUrl: await admin.eval('location.href'), adminText: await admin.eval('document.body.innerText.slice(0,1500)') } } catch {}
  try { result.failureState = { ...(result.failureState || {}), userUrl: await user.eval('location.href'), userText: await user.eval('document.body.innerText.slice(0,1500)') } } catch {}
  try { await admin.shot('99-admin-failure') } catch {}
  try { await user.shot('99-user-failure') } catch {}
} finally {
  result.failed = failed
  result.exceptions = { admin: admin.exceptions, user: user.exceptions }
  result.consoleErrors = { admin: admin.consoleErrors, user: user.consoleErrors }
  result.finishedAt = new Date().toISOString()
  writeFileSync(`${dir}/t19-ui-preview-result.json`, JSON.stringify(result, null, 2))
  admin.close(); user.close()
  console.log(JSON.stringify(result, null, 2))
  if (failed) process.exitCode = 1
}
