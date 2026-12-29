import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { setTimeout as pause } from 'node:timers/promises'
import { api, day, login, seed, sql } from './lab.mjs'
import { environment, rounds, save, seconds, smoke, summarize, warm } from './measure.mjs'

const port = Number(process.env.PERF_PORT || 18239)
const operation = process.argv[2]
assert.ok(['seed', 'p08', 'p10'].includes(operation), 'Expected seed, p08 or p10')

const scalar = query => Number(sql(query))
const snapshot = () => sql(`SELECT (SELECT COUNT(*) FROM store),
  (SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id WHERE o.order_no LIKE 'HIST%'),
  (SELECT COUNT(*) FROM vehicle),(SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'MSA%' AND status='RENTING')`)

if (operation === 'seed') {
  const existing = snapshot()
  if (existing === '100\t100000\t1000\t202') {
    console.log('Multi-store fixture already present:', existing)
  } else {
    assert.equal(scalar('SELECT COUNT(*) FROM store'), 6, 'Use a fresh demo database')
    await seed(100000)
    sql(`SET @today='${day(0)}';\n` + readFileSync(new URL('./multistore.sql', import.meta.url), 'utf8'))
  }
  assert.equal(snapshot(), '100\t100000\t1000\t202')
  console.log('Stores, historical appointments, cars, active fixture orders:', snapshot())
} else {
  assert.equal(snapshot(), '100\t100000\t1000\t202', 'Run seed first')
  save('environment', { ...environment(), operation, base: 'c3f1c5f', snapshot: snapshot().split('\t').map(Number) })
  if (operation === 'p08') await p08()
  if (operation === 'p10') await p10()
}

async function request(path, token, body, key = randomUUID()) {
  const res = await fetch(`http://127.0.0.1:${port}/api/v1/${path}`, {
    method: body ? 'POST' : 'GET', redirect:'error', signal:AbortSignal.timeout(15000),
    headers: { Authorization: `Bearer ${token}`, ...(body && {
      'Content-Type': 'application/json', 'Idempotency-Key': key
    }) }, body: body && JSON.stringify(body)
  })
  if (res.status >= 500) throw Object.assign(Error(`HTTP ${res.status}`), { technical: true })
  const json = await res.json()
  return { status: res.status, code: json.code, data: json.data }
}

function transient(error) {
  return error.technical || /^HTTP 5\d\d/.test(error.message)
    || ['TimeoutError', 'AbortError', 'TypeError', 'SyntaxError'].includes(error.name)
}

async function retryFixture(action, onRetry = () => {}) {
  for (let attempt = 0; ; attempt++) {
    try {
      return await action()
    } catch (error) {
      if (!transient(error) || attempt === 2) throw error
      onRetry()
      await pause(250 * (attempt + 1))
    }
  }
}

async function setupSessions(n) {
  const rows = sql(`SELECT id,pickup_store_id FROM rental_order WHERE order_no LIKE 'MSA%' ORDER BY order_no LIMIT ${n}`)
    .split('\n').map(row => row.split('\t').map(Number))
  const clients = []
  for (let start = 0; start < rows.length; start += 10) {
    const batch = rows.slice(start, start + 10)
    clients.push(...await Promise.all(batch.map(async ([id, store], offset) => {
      const name = 'perfuser' + (start + offset)
      const token = await retryFixture(() => login(name))
      const client = { id, store, token, name }
      await readAppointment(client)
      return client
    })))
  }
  return clients
}

async function readAppointment(client) {
  const order = await retryFixture(() => api(`orders/${client.id}`, client.token))
  assert.equal(order.status, 'RENTING')
  client.appointment = order.appointment
}

function route(client) {
  return `orders/${client.id}/return-appointments`
}

function submit(client, { storeId = client.store, date = day(4), hour = 11, fee = 0 } = {}) {
  const body = { storeId, date, hour, fee, abnormal: false, previousId: client.appointment?.id ?? null }
  return { path: route(client), body, token: client.token, check: order => {
    assert.equal(order.status, 'RENTING')
    assert.equal(Number(order.id), client.id)
    const item = order.appointment
    assert.equal(item.status, 'PENDING')
    assert.equal(item.storeId, storeId)
    assert.equal(item.appointmentDate, date)
    assert.equal(item.startHour, hour)
    assert.equal(Number(item.fee), fee)
    client.appointment = item
  } }
}

function cancel(client) {
  const id = client.appointment.id
  return { path: `${route(client)}/${id}/cancel`, body: {}, token: client.token, check: order => {
    assert.equal(order.appointment.id, id)
    assert.equal(order.appointment.status, 'CANCELLED')
    client.appointment = order.appointment
  } }
}

async function send(op, key) {
  const result = await request(op.path, op.token, op.body, key)
  assert.ok(result.status >= 200 && result.status < 300 && result.code === 'OK', `${op.path} HTTP ${result.status} ${result.code}`)
  op.check(result.data)
  return result.data
}

function fixtureWrite(op, onRetry) {
  const key = randomUUID()
  return retryFixture(() => send(op, key), onRetry)
}

async function clear(client, perform = fixtureWrite) {
  if (['PENDING', 'APPROVED'].includes(client.appointment?.status)) await perform(cancel(client))
}

async function timed(label, op) {
  const start = performance.now()
  try {
    const data = await send(op)
    const appointmentId = data?.appointment?.id ?? data?.resourceId
    return { label, ms: performance.now() - start, appointmentId }
  } catch (error) {
    const technical = transient(error)
    return { label, ms: performance.now() - start, error: error.message.slice(0, 180), technical }
  }
}

async function measure(name, clients, duration, steps, limits, verifyBatch) {
  const samples = []
  const warmFailures = []
  const start = performance.now()
  const sampling = start + warm * 1000
  const end = sampling + duration * 1000
  const collect = async ({ label, op }, sent) => {
    const sample = await timed(label, op)
    if (sent >= sampling) samples.push(sample)
    else if (sample.error) warmFailures.push(sample)
    return sample
  }
  if (verifyBatch) {
    for (let turn = 0; performance.now() < end; turn++) {
      const prepared = await Promise.all(clients.map((client, index) => steps(client, turn, index)))
      const sent = performance.now()
      if (sent >= end) break
      const results = await Promise.all(prepared.map(item => collect(item, sent)))
      await Promise.all(results.map((sample, index) => {
        if (sample.technical) return readAppointment(clients[index])
      }))
    }
  } else {
    await Promise.all(clients.map(async (client, index) => {
      let turn = 0
      while (performance.now() < end) {
        const prepared = await steps(client, turn++, index)
        const sent = performance.now()
        if (sent >= end) break
        const result = await collect(prepared, sent)
        if (result.technical && ['submit', 'reschedule', 'cancel'].includes(prepared.label)) await readAppointment(client)
      }
    }))
  }
  const report = Object.keys(limits).map(label => summarize(label, samples.filter(s => s.label === label), duration, limits[label]))
  const database = verifyBatch?.(samples)
  save(name, { report, samples, warmFailures, database, sessions: clients.length, warm, duration })
  console.table(report)
  assert.ok(!database || database.matched, `${name} did not match the database ledger`)
  return report
}

function appointmentLedger(label, firstEvent, samples) {
  const actions = { submit: 'RETURN_APPLY', reschedule: 'RETURN_APPLY', cancel: 'RETURN_CANCEL',
    approve: 'RETURN_APPROVE', reject: 'RETURN_REJECT' }
  const matchedIds = sql(`SELECT e.payload->>'$.id' AS appointment_id
    FROM order_event e JOIN rental_order o ON o.id=e.order_id
    WHERE e.id>${firstEvent} AND o.order_no LIKE 'MSA%' AND e.action='${actions[label]}'
    GROUP BY appointment_id HAVING COUNT(*)=1`).split(/\r?\n/)
  const ledger = new Set(matchedIds)
  const success = samples.filter(sample => !sample.error)
  const responses = new Set(success.map(sample => String(sample.appointmentId)))
  const verified = [...responses].filter(id => ledger.has(id)).length
  return { responses: success.length, verified, matched: success.length > 0 && verified === success.length }
}

async function p08() {
  const actions = Object.entries({ submit: 1000, reschedule: 800, cancel: 800, approve: 1000, reject: 1000 })
  const option = name => process.argv.find(value => value.startsWith(`--${name}=`))?.split('=')[1]
  const firstRound = Number(option('from-round') ?? 1)
  const firstCase = [...actions.map(([label]) => label), 'competition'].indexOf(option('from-case') ?? 'submit')
  assert.ok(Number.isInteger(firstRound) && firstRound >= 1 && firstRound <= rounds && firstCase >= 0)
  let passed = true
  for (let round = firstRound; round <= rounds; round++) {
    const clients = await setupSessions(202)
    const approvers = []
    for (let i = 0; i < 50; i += 10) {
      approvers.push(...await Promise.all(Array.from({ length: 10 }, (_, j) => retryFixture(() => login(`perfadmin${i + j}`, true)))))
    }
    for (const [label, limit] of actions.slice(round === firstRound ? firstCase : 0)) {
      const decision = label === 'approve' || label === 'reject'
      const firstEvent = scalar('SELECT MAX(id) FROM order_event')
      let preparationRetries = 0
      const prepare = op => fixtureWrite(op, () => { preparationRetries++ })
      const report = await measure(`p08-${label}-${round}`, clients.slice(0, decision ? 50 : 100), seconds, async (client, turn, index) => {
        await clear(client, prepare)
        if (label !== 'submit') await prepare(submit(client))
        if (label === 'cancel') return { label, op: cancel(client) }
        if (decision) {
          const item = client.appointment
          return { label, op: {
            path: `admin/${route(client)}/${item.id}/decision`, token: approvers[index],
            body: { decision: label === 'approve' ? 'APPROVE' : 'REJECT', reason: label === 'reject' ? 'Fixture rejection' : null },
            check: result => { client.appointment = { ...item, status: label === 'approve' ? 'APPROVED' : 'REJECTED' }; assert.equal(result.status, client.appointment.status) }
          } }
        }
        return { label, op: submit(client, { hour: label === 'reschedule' ? 12 : 11 }) }
      }, { [label]: limit }, samples => ({ ...appointmentLedger(label, firstEvent, samples), preparationRetries }))
      passed = report.every(result => result.pass) && passed
    }
    await Promise.all(clients.map(client => clear(client)))
    await compete(clients, round)
  }
  assert.ok(passed, 'One or more P08 latency or correctness checks failed')
}

async function compete(clients, round) {
  const date = day(3)
  const [first, second, ...runners] = clients
  const choices = await Promise.all(clients.map(async client => ({ storeId: 1, date, hour: 10,
    fee: Number((await api(`orders/${client.id}/return-slots?storeId=1&date=${date}`, client.token)).fee) })))
  const query = `SELECT COUNT(*) FROM return_appointment WHERE store_id=1 AND appointment_date='${date}' AND start_hour=10 AND active_order IS NOT NULL`
  const events = () => scalar("SELECT COUNT(*) FROM order_event e JOIN rental_order o ON o.id=e.order_id WHERE o.order_no LIKE 'MSA%' AND e.action='RETURN_APPLY'")
  await fixtureWrite(submit(first, choices[0]))
  await fixtureWrite(submit(second, choices[1]))
  assert.equal(scalar(query), 2)
  const eventBefore = events()
  const begin = performance.now()
  const results = await Promise.all(runners.map(async (client, i) => {
    const op = submit(client, choices[i + 2])
    const result = await request(op.path, op.token, op.body)
    if (result.status === 200 && result.code === 'OK') op.check(result.data)
    return { status: result.status, code: result.code, ms: performance.now() - begin }
  }))
  const successes = results.filter(r => r.status === 200 && r.code === 'OK').length
  const conflicts = results.filter(r => r.status === 409 && r.code === 'SLOT_FULL').length
  const occupied = scalar(query)
  const addedEvents = events() - eventBefore
  save(`p08-competition-${round}`, { successes, conflicts, occupied, addedEvents, results })
  assert.deepEqual([successes, conflicts, occupied, addedEvents], [1, 199, 3, 1])

  await fixtureWrite(submit(first, { hour: 12 }))
  const previous = await api(`orders/${first.id}`, first.token)
  // Fill the just-released seat with the first unsuccessful contender.
  const loser = runners[results.findIndex(result => result.code === 'SLOT_FULL')]
  await fixtureWrite(submit(loser, choices[clients.indexOf(loser)]))
  const change = submit(first, choices[0])
  const denied = await request(change.path, change.token, change.body)
  assert.deepEqual([denied.status, denied.code], [409, 'SLOT_FULL'])
  const unchanged = await api(`orders/${first.id}`, first.token)
  for (const key of ['appointment', 'returnStoreId', 'relocationFee']) assert.deepEqual(unchanged[key], previous[key])
  assert.equal(scalar(query), 3)
  const wrongOrder = await request(`orders/${second.id}`, first.token)
  assert.equal(wrongOrder.status, 404)
  await Promise.all(clients.map(client => clear(client)))
  assert.equal(scalar(query), 0)
  console.log(`P08 round ${round}: 1 success, 199 SLOT_FULL, one event, full-slot change preserved`)
}

async function p10() {
  const inventory = () => sql('SELECT id,home_store_id,current_store_id,status FROM vehicle ORDER BY id')
  const beforeInventory = inventory()
  const clients = await setupSessions(80)
  const byStore = new Map(sql('SELECT current_store_id,MIN(id) FROM vehicle WHERE status=\'LISTED\' AND id BETWEEN 1001 AND 1599 GROUP BY current_store_id')
    .split('\n').map(row => row.split('\t').map(Number)))
  assert.equal(byStore.size, 100)
  let admin = await login('admin', true)
  let monitorLogin = performance.now()
  for (let i = 0; i < 20; i++) {
    const name = i < 10 ? `perfadmin${i}` : `perfadmin${i + 10}`
    clients.push({ name, token: await login(name, true), admin: true, store: i < 10 ? i + 1 : null })
  }
  const coverage = new Set()
  const duration = smoke ? 15 : 1800
  const resources = []
  const monitor = async () => {
    if (performance.now() - monitorLogin >= 24 * 60000) {
      admin = await login('admin', true)
      monitorLogin = performance.now()
    }
    const app = await api('admin/monitor', admin)
    const lockWaits = Number(sql("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'").split('\t')[1])
    assert.ok(Number.isFinite(lockWaits))
    resources.push({ app, lockWaits, sessions: clients.length })
  }
  await monitor()
  let monitoringError
  const timer = setInterval(() => {
    monitor().then(() => console.log(`P10 resource sample ${resources.length}; stores=${coverage.size}`))
      .catch(error => { monitoringError ??= error })
  }, 60000)
  const refreshStart = performance.now() + (warm + duration - 360) * 1000
  const refresh = []
  const limits = { vehicles: null, quotes: null, slots: null, submit: null, reschedule: null, cancel: null, branch: null, returns: null, network: null, transfers: null }
  let report
  try {
    await Promise.all(clients.slice(60, 80).map(client => clear(client)))
    report = await measure('p10-mixed', clients, duration, async (client, turn, i) => {
      await pause(250)
      if (!smoke && !client.refreshed && performance.now() >= refreshStart + (i % 10) * 10000) {
        const started = performance.now()
        client.token = await login(client.name, client.admin)
        refresh.push(performance.now() - started)
        client.refreshed = true
      }
      let label, op
      if (i < 40) {
        const pickup = (i + Math.floor(turn / 2) * 40) % 100 + 1
        const range = { pickupStoreId: pickup, returnStoreId: pickup, startDate: day(1), endDate: day(2) }
        label = turn % 2 === 0 ? 'vehicles' : 'quotes'
        op = label === 'vehicles' ? { path: 'vehicles?' + new URLSearchParams(range), check: data => {
          assert.ok(data.items.length && data.items.every(car => car.currentStoreId === pickup)); coverage.add(pickup)
        } } : { path: 'quotes', body: { ...range, vehicleId: String(byStore.get(pickup)) }, check: data => {
          assert.ok(data.quoteFingerprint && data.pickupStoreId === pickup && data.returnStoreId === pickup)
        } }
      } else if (i < 60) {
        label = 'slots'
        op = { path: `orders/${client.id}/return-slots?storeId=${client.store}&date=${day(4)}`,
          check: data => assert.ok(data.slots.length && data.slots.every(slot => slot.remaining >= 0)) }
      } else if (i < 80) {
        label = ['submit', 'reschedule', 'cancel'][turn % 3]
        if (label !== 'submit' && client.appointment?.status !== 'PENDING') label = 'submit'
        op = label === 'cancel' ? cancel(client) : submit(client, { hour: label === 'reschedule' ? 12 : 11 })
      } else if (client.store) {
        label = turn % 2 ? 'returns' : 'branch'
        op = label === 'branch' ? { path: 'admin/network', check: data => assert.deepEqual(data.branches.map(b => b.id), [client.store]) }
          : { path: 'admin/returns', check: data => assert.ok(data.every(item => item.storeId === client.store)) }
      } else {
        label = turn % 2 ? 'transfers' : 'network'
        op = label === 'network' ? { path: 'admin/network', check: data => assert.equal(data.branches.length, 100) }
          : { path: 'admin/transfers', check: data => assert.ok(Array.isArray(data)) }
      }
      return { label, op: { ...op, token: client.token } }
    }, limits)
  } finally {
    clearInterval(timer)
    await monitor()
    save('p10-resources', { resources, refresh, stores: [...coverage].sort((a, b) => a - b), monitoringError: monitoringError?.message })
  }
  assert.ifError(monitoringError)
  assert.equal(new Set(resources.map(row => row.app.process.pid)).size, 1)
  const overbooked = scalar(`SELECT COUNT(*) FROM (SELECT a.store_id,a.appointment_date,a.start_hour
    FROM return_appointment a JOIN store_time_slot t USING(store_id,start_hour) WHERE a.active_order IS NOT NULL
    GROUP BY a.store_id,a.appointment_date,a.start_hour,t.capacity HAVING COUNT(*)>t.capacity) conflicts`)
  const after = snapshot()
  const inventoryUnchanged = inventory() === beforeInventory
  save('p10-invariants', { overbooked, snapshot: after, inventoryUnchanged,
    seenStores: coverage.size, sessionsRefreshed: refresh.length })
  assert.equal(overbooked, 0)
  assert.equal(after, '100\t100000\t1000\t202')
  assert.ok(inventoryUnchanged)
  assert.ok(report.every(result => result.pass), 'P10 has failed interface groups')
  if (!smoke) assert.deepEqual([coverage.size, refresh.length], [100, 100])
  console.log(`P10: ${coverage.size} stores, ${refresh.length} re-logins, ${resources.length} resource samples`)
}
