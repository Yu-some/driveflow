import assert from 'node:assert/strict'
import { api, day, login, sql } from './lab.mjs'
import { environment, measure, rounds, save } from './measure.mjs'

const selected = process.argv.find(argument => argument.startsWith('--case='))?.split('=')[1]
const cases = ['slots', 'network-branch', 'network-hq', 'stores', 'vehicles-local', 'vehicles-cross',
  'quotes-same', 'quotes-local', 'quotes-cross']
assert.ok(!selected || cases.includes(selected), 'Unknown P07 scenario')
const dayOfReturn = day(4)
const snapshot = sql(`SELECT (SELECT COUNT(*) FROM store),(SELECT COUNT(*) FROM vehicle),
  (SELECT COUNT(*) FROM user_account WHERE role='USER'),
  (SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'HIST%'),
  (SELECT COUNT(*) FROM return_appointment a JOIN rental_order o ON o.id=a.order_id
     WHERE o.order_no LIKE 'HIST%' AND a.status IN ('COMPLETED','REJECTED','CANCELLED','EXPIRED'))`).split('\t').map(Number)
assert.deepEqual(snapshot, [100, 1000, 10000, 100000, 100000], 'Run the isolated multi-store seed first')
save('p07-environment', { ...environment(), stores: snapshot[0], vehicles: snapshot[1],
  accounts: snapshot[2], historicalOrders: snapshot[3], historicalAppointments: snapshot[4] })

const sqlRows = query => sql(query).split(/\r?\n/).filter(Boolean).map(row => row.split('\t'))
const money = amount => Math.round(Number(amount) * 100)
async function sessions(names, admin = false) {
  const result = []
  for (let start = 0; start < names.length; start += 10) {
    result.push(...await Promise.all(names.slice(start, start + 10).map(name => login(name, admin))))
  }
  assert.equal(new Set(result).size, names.length)
  return result
}
let passed = true
for (const label of selected ? [selected] : cases) {
  const { count, threshold, send, check, cleanup } = await prepare(label)
  try {
    for (let round = 1; round <= rounds; round++) {
      const request = index => ({ send: () => send(index), check: data => check(data, index) })
      const [result] = await measure(`p07-${label}-${round}`, count, [label], request, 250, { [label]: threshold })
      passed &&= result.pass
    }
  } finally {
    cleanup?.()
  }
}
if (!passed) process.exitCode = 1

async function prepare(label) {
  if (label === 'slots') {
    const orders = sqlRows("SELECT id FROM rental_order WHERE order_no LIKE 'MSA%' ORDER BY order_no LIMIT 202").map(([id]) => id)
    assert.equal(orders.length, 202)
    const users = await sessions(Array.from({ length: 100 }, (_, i) => 'perfuser' + i))
    const [[capacity10], [capacity11]] = sqlRows('SELECT capacity FROM store_time_slot WHERE store_id=1 AND start_hour IN (10,11) ORDER BY start_hour')
    const cleanup = () => sql(`DELETE FROM return_appointment WHERE note='p07-closeout-fixture';
      UPDATE store_time_slot SET capacity=CASE start_hour WHEN 10 THEN ${Number(capacity10)} ELSE ${Number(capacity11)} END
      WHERE store_id=1 AND start_hour IN (10,11);`)
    try {
      sql(`DELETE FROM return_appointment WHERE note='p07-closeout-fixture';
      UPDATE store_time_slot SET capacity=3 WHERE store_id=1 AND start_hour=10;
      UPDATE store_time_slot SET capacity=0 WHERE store_id=1 AND start_hour=11;
      INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status)
      VALUES (${orders[0]},1,'${dayOfReturn}',10,0,'p07-closeout-fixture',0,'APPROVED'),
             (${orders[100]},1,'${dayOfReturn}',10,0,'p07-closeout-fixture',0,'PENDING'),
             (${orders[200]},1,'${dayOfReturn}',10,0,'p07-closeout-fixture',0,'PENDING');`)
      const read = (index, date) => api(`orders/${orders[index]}/return-slots?storeId=1&date=${date}`, users[index])
      const slot = (result, hour) => result.slots.find(value => value.hour === hour)?.remaining
      assert.equal(slot(await read(1, dayOfReturn), 10), 0, 'full slot')
      assert.equal(slot(await read(1, dayOfReturn), 11), 0, 'disabled slot')
      assert.equal(slot(await read(1, day(5)), 10), 3, 'independent date')
      sql(`UPDATE return_appointment SET status='CANCELLED' WHERE order_id=${orders[200]} AND note='p07-closeout-fixture'`)
      save('p07-slots-fixture', { capacity: 3, pending: 1, approved: 1, fullSlotChecked: true, disabledSlotChecked: true,
        nextDayChecked: true, ownerRemaining: 2, otherRemaining: 1 })
      return { count: 100, threshold: 300, cleanup, send: index => read(index, dayOfReturn), check: (result, index) => {
        assert.equal(slot(result, 10), index === 0 ? 2 : 1)
        assert.equal(slot(result, 11), 0)
      } }
    } catch (error) {
      cleanup()
      throw error
    }
  }

  if (label.startsWith('network-')) {
    const hq = label === 'network-hq'
    sql(`INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status,store_id)
      SELECT CONCAT('p07branch',s.id),u.password_hash,'P07 branch','ADMIN','ACTIVE',s.id
      FROM store s JOIN user_account u ON u.username='admin' WHERE s.id<=50;
      INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status)
      SELECT CONCAT('p07hq',s.id),u.password_hash,'P07 headquarters','ADMIN','ACTIVE'
      FROM store s JOIN user_account u ON u.username='admin' WHERE s.id<=50;`)
    const tokens = await sessions(Array.from({ length: 50 }, (_, n) => (hq ? 'p07hq' : 'p07branch') + (n + 1)), true)
    const totals = new Map(sqlRows(`SELECT s.id,
      (SELECT COUNT(*) FROM vehicle v WHERE v.current_store_id=s.id AND v.status='LISTED'),
      (SELECT COUNT(*) FROM handover h WHERE h.store_id=s.id AND h.kind='IN'),
      (SELECT COALESCE(SUM(p.paid_amount),0) FROM settlement p JOIN rental_order o ON o.id=p.order_id WHERE o.return_store_id=s.id),
      (SELECT COUNT(*) FROM vehicle_transfer v WHERE v.to_store_id=s.id AND v.order_id IS NOT NULL)
      FROM store s`).map(([store, fleet, returned, revenue, transfers]) =>
        [Number(store), [Number(fleet), Number(returned), money(revenue), Number(transfers)]]))
    return { count: 50, threshold: 2000, send: index => api('admin/network', tokens[index]), check: (data, index) => {
      assert.equal(data.branches.length, hq ? snapshot[0] : 1)
      if (!hq) {
        assert.equal(Number(data.branches[0].id), index + 1)
        assert.ok(data.slots.every(item => Number(item.storeId) === index + 1))
        assert.ok(data.flows.every(item => [Number(item.fromId), Number(item.toId)].includes(index + 1)))
      }
      for (const branch of data.branches) assert.deepEqual(
        [Number(branch.fleet), Number(branch.returned), money(branch.revenue), Number(branch.crossReturns)],
        totals.get(Number(branch.id)))
    } }
  }

  const tokens = label === 'stores' ? [] : await sessions(Array.from({ length: 100 }, (_, i) => 'perfuser' + i))
  if (label === 'stores') {
    const expected = new Map(sqlRows(`SELECT s.id,s.city,s.name,s.open_hour,s.close_hour,
      GROUP_CONCAT(t.capacity ORDER BY t.start_hour) FROM store s JOIN store_time_slot t ON t.store_id=s.id
      AND t.start_hour>=s.open_hour AND t.start_hour<s.close_hour GROUP BY s.id`)
      .map(([id, city, name, open, close, capacities]) => [Number(id), [city, name, Number(open), Number(close), capacities]]))
    assert.equal(expected.size, snapshot[0])
    return { count: 100, threshold: 300, send: () => api('stores'), check: stores => {
      assert.equal(stores.length, expected.size)
      assert.equal(new Set(stores.map(store => store.id)).size, expected.size)
      for (const store of stores) assert.deepEqual(
        [store.city, store.name, store.openHour, store.closeHour, store.capacities.join(',')], expected.get(Number(store.id)))
    } }
  }
  const car = Number(sql('SELECT MIN(id) FROM vehicle WHERE id BETWEEN 1001 AND 1100 AND current_store_id=1 AND status=\'LISTED\''))
  assert.ok(car)
  const routeFor = type => ({ same: 1, local: 2, cross: 4 })[type]
  const target = routeFor(label.split('-')[1])
  const range = { startDate: day(14), endDate: day(21), pickupStoreId: 1, returnStoreId: target }
  const query = 'vehicles?' + new URLSearchParams({ ...range, size: 100 })
  if (label.startsWith('vehicles-')) return { count: 100, threshold: 500, send: index => api(query, tokens[index]), check: result => {
    assert.ok(result.items.some(item => Number(item.id) === car))
    assert.ok(result.items.every(item => Number(item.currentStoreId) === 1 && Number(item.totalPrice) > 0))
  } }
  const body = { ...range, vehicleId: String(car) }
  const expectedFee = { same: 0, local: 5000, cross: 20000 }[label.split('-')[1]]
  return { count: 100, threshold: 300, send: index => api('quotes', tokens[index], body), check: quote => {
    assert.equal(money(quote.relocationFee), expectedFee)
    assert.equal(quote.items.reduce((total, item) => total + money(item.amount), 0), money(quote.total))
    assert.ok(quote.quoteFingerprint)
  } }
}
