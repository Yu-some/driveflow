import assert from 'node:assert/strict'
import { api, day, login, sql, uploadHandoverPhoto } from './lab.mjs'
import { environment, rounds, save, seconds, summarize, warm } from './measure.mjs'

const cases = { 'return-normal': 1500, 'return-maintenance': 1500, 'transfer-submit': 1000,
  'transfer-confirm': 1000, 'transfer-reject': 1000 }
const selected = process.argv.find(argument => argument.startsWith('--case='))?.split('=')[1]
assert.ok(!selected || Object.hasOwn(cases, selected), 'Unknown P09 scenario')
const rows = statement => sql(statement).split(/\r?\n/).filter(Boolean).map(row => row.split('\t').map(Number))
const fleetSize = Number(sql('SELECT COUNT(*) FROM vehicle'))
assert.equal(fleetSize, 1000, 'Run the isolated multi-store seed first')
assert.equal(Number(sql("SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'MSA%'")), 202)
save('p09-environment', { ...environment(), fleetSize, concurrency: 50 })

const tokens = []
sql(`INSERT IGNORE INTO user_account(username,password_hash,nickname,role,status)
  SELECT CONCAT('p09hq',s.id-1),u.password_hash,'P09 operator','ADMIN','ACTIVE'
  FROM store s JOIN user_account u ON u.username='admin' WHERE s.id<=50`)
for (let start = 0; start < 50; start += 10) {
  tokens.push(...await Promise.all(Array.from({ length: 10 }, (_, n) => login('p09hq' + (start + n), true))))
}
assert.equal(new Set(tokens).size, 50)

let passed = true
for (const [label, limit] of Object.entries(cases).filter(([name]) => !selected || selected === name)) {
  const fixture = label.startsWith('return-') ? await returnFixture(label.endsWith('maintenance'))
    : transferFixture(label.slice('transfer-'.length))
  for (let round = 1; round <= rounds; round++) {
    const result = await run(label, fixture, limit)
    save(`p09-${label}-${round}`, result)
    console.log(JSON.stringify({ round, ...result.summary, matchedBatches: result.matchedBatches, batches: result.batches }))
    passed &&= result.summary.pass
  }
  fixture.reset()
}
if (!passed) process.exitCode = 1

async function run(label, fixture, limit) {
  const samples = []
  let batches = 0
  let matchedBatches = 0
  let preparationMs = 0
  let sampledBatches = 0
  let warmFailures = 0
  const begin = performance.now()
  const warmEnd = begin + warm * 1000
  const end = warmEnd + seconds * 1000
  while (performance.now() < end) {
    const prep = performance.now()
    const commands = fixture.reset()
    // 留出准备间隔，再同步放行 50 个已登录的独立会话。
    await new Promise(resolve => setTimeout(resolve, 250))
    const sent = performance.now()
    preparationMs += sent - prep
    if (sent >= end) break
    const batch = await Promise.all(commands.map(async ([path, body], index) => {
      const start = performance.now()
      try {
        const data = await api(path, tokens[index], body)
        const ms = performance.now() - start
        fixture.check(data, index)
        return { ms }
      } catch (error) {
        return { ms: performance.now() - start, error: String(error.message).slice(0, 160),
          technical: /^HTTP 5/.test(error.message) || ['TypeError', 'TimeoutError', 'AbortError'].includes(error.name) }
      }
    }))
    const matched = fixture.verify()
    batches++
    if (matched) matchedBatches++
    if (sent >= warmEnd) {
      sampledBatches++
      samples.push(...batch)
    } else warmFailures += batch.filter(sample => sample.error).length
  }
  const summary = summarize(label, samples, seconds, limit)
  summary.pass &&= batches === matchedBatches && warmFailures === 0 && sampledBatches > 0
  return { summary, samples, warm, seconds, sessions: tokens.length, batches, sampledBatches, matchedBatches, warmFailures,
    preparationMs: Math.round(preparationMs), checks: fixture.checks }
}

async function returnFixture(maintenance) {
  const data = rows(`SELECT o.id,o.vehicle_id,o.pickup_store_id,1+MOD(o.pickup_store_id,100)
                        FROM rental_order o WHERE o.order_no LIKE 'MSA%' ORDER BY o.order_no LIMIT 50 OFFSET 150`)
  assert.equal(data.length, 50)
  const ids = data.map(item => item[0]).join(',')
  const cars = data.map(item => item[1]).join(',')
  const startHistory = Number(sql('SELECT COALESCE(MAX(id),0) FROM vehicle_status_history'))
  const photos = []
  for (const token of tokens) photos.push(await uploadHandoverPhoto(token))
  function reset() {
    sql(`START TRANSACTION;
      DELETE hp FROM handover_photo hp JOIN handover h ON h.id=hp.handover_id
        WHERE h.order_id IN (${ids}) AND h.kind='IN';
      DELETE FROM handover WHERE order_id IN (${ids}) AND kind='IN';
      DELETE FROM vehicle_transfer WHERE order_id IN (${ids});
      DELETE FROM return_appointment WHERE order_id IN (${ids}) AND note='p09-closeout';
      DELETE FROM vehicle_status_history WHERE vehicle_id IN (${cars}) AND id>${startHistory};
      UPDATE vehicle v JOIN rental_order o ON o.vehicle_id=v.id
        SET v.current_store_id=o.pickup_store_id,v.status='LISTED' WHERE o.id IN (${ids});
      UPDATE vehicle_status_history h JOIN
          (SELECT vehicle_id,MAX(id) id FROM vehicle_status_history WHERE vehicle_id IN (${cars}) GROUP BY vehicle_id) latest
          ON latest.id=h.id SET h.valid_to=NULL;
      UPDATE rental_order SET status='RENTING',return_store_id=1+MOD(pickup_store_id,100),
        relocation_fee=200,bill_no=NULL,bill_frozen_at=NULL,final_bill_snapshot=NULL,overdue_amount=NULL
        WHERE id IN (${ids});
      INSERT INTO return_appointment(order_id,store_id,appointment_date,start_hour,abnormal,note,fee,status)
        SELECT id,return_store_id,'${day(4)}',10,0,'p09-closeout',relocation_fee,'APPROVED' FROM rental_order WHERE id IN (${ids});
      COMMIT;`)
    return data.map(([id], index) => [`admin/orders/${id}/return`,
      { mileageKm: 300, condition: 'P09 fixture', maintenance, photoIds: [photos[index]] }])
  }
  return { reset,
    check: (order, index) => {
      assert.equal(Number(order.id), data[index][0])
      assert.equal(Number(order.returnStoreId), data[index][3])
      assert.equal(order.status, 'RETURNED')
    },
    verify: () => {
      const result = rows(`SELECT (SELECT COUNT(*) FROM vehicle),
       COUNT(CASE WHEN o.status='RETURNED' AND v.current_store_id=o.return_store_id
         AND v.home_store_id=o.pickup_store_id AND v.status='${maintenance ? 'MAINTENANCE' : 'LISTED'}'
         AND o.bill_no IS NOT NULL AND o.final_bill_snapshot IS NOT NULL
         AND (SELECT COUNT(*) FROM handover h JOIN handover_photo p ON p.handover_id=h.id
           WHERE h.order_id=o.id AND h.kind='IN' AND h.mileage_km=300 AND h.store_id=o.return_store_id)=1
         AND (SELECT COUNT(*) FROM vehicle_transfer t WHERE t.order_id=o.id AND t.status='COMPLETED'
           AND t.from_store_id=o.pickup_store_id AND t.to_store_id=o.return_store_id)=1
         AND (SELECT COUNT(*) FROM return_appointment a WHERE a.order_id=o.id AND a.note='p09-closeout'
           AND a.status='COMPLETED')=1 THEN 1 END)
       FROM rental_order o JOIN vehicle v ON v.id=o.vehicle_id WHERE o.id IN (${ids})`)[0]
      return result[0] === fleetSize && result[1] === 50
    },
    checks: ['inventory', 'destination', 'vehicle condition', 'closed appointment', 'frozen bill', 'linked photo', 'unique handover and transfer']
  }
}

function transferFixture(action) {
  const data = rows(`SELECT id,current_store_id,1+MOD(current_store_id,100)
    FROM vehicle WHERE id BETWEEN 1001 AND 1200 AND status='LISTED'
      AND NOT EXISTS(SELECT 1 FROM rental_order WHERE vehicle_id=vehicle.id AND status IN ('PENDING','APPROVED','RENTING'))
    ORDER BY id LIMIT 50`)
  assert.equal(data.length, 50)
  const ids = data.map(item => item[0]).join(',')
  const creator = Number(sql("SELECT id FROM user_account WHERE username='admin'"))
  let pendingIds = []
  function reset() {
    const original = `CASE id ${data.map(([id, from]) => `WHEN ${id} THEN ${from}`).join(' ')} END`
    sql(`START TRANSACTION;
      DELETE FROM vehicle_transfer WHERE vehicle_id IN (${ids}) AND order_id IS NULL;
      UPDATE vehicle SET current_store_id=${original} WHERE id IN (${ids});
      ${action !== 'submit' ? `INSERT INTO vehicle_transfer(vehicle_id,from_store_id,to_store_id,operator_id,status)
         VALUES ${data.map(([id, from, to]) => `(${id},${from},${to},${creator},'PENDING')`).join(',')};` : ''}
      COMMIT;`)
    if (action === 'submit') return data.map(([vehicleId, , toStoreId]) => ['admin/transfers', { vehicleId, toStoreId }])
    pendingIds = rows(`SELECT id FROM vehicle_transfer WHERE vehicle_id IN (${ids}) AND status='PENDING'
      ORDER BY vehicle_id`).map(([id]) => String(id))
    assert.equal(pendingIds.length, data.length)
    return pendingIds.map(id => [`admin/transfers/${id}/decision`, { approve: action === 'confirm' }])
  }
  const status = { submit: 'PENDING', confirm: 'COMPLETED', reject: 'REJECTED' }[action]
  return { reset, check: (response, index) => {
    if (action === 'submit') assert.equal(response, status)
    else assert.equal(String(response), pendingIds[index])
  },
    verify: () => {
      const actual = rows(`SELECT t.vehicle_id,t.from_store_id,t.to_store_id,v.current_store_id,v.home_store_id,
          t.status='${status}',t.moved_at IS NOT NULL
        FROM vehicle_transfer t JOIN vehicle v ON v.id=t.vehicle_id
        WHERE t.vehicle_id IN (${ids}) AND t.order_id IS NULL ORDER BY t.vehicle_id`)
      return Number(sql('SELECT COUNT(*) FROM vehicle')) === fleetSize
        && actual.length === data.length && actual.every(([id, from, to, current, home, state, moved], index) =>
          id === data[index][0] && from === data[index][1] && to === data[index][2] && home === from && state === 1
          && current === (action === 'confirm' ? to : from) && moved === (action === 'confirm' ? 1 : 0))
    },
    checks: ['unique transfer', 'origin and destination', 'asset ownership', 'fleet size', 'move timestamp']
  }
}
