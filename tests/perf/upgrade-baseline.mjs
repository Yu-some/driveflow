import assert from 'node:assert/strict'
import { api, day, login, sql, uploadHandoverPhoto } from './lab.mjs'
import { environment, save, summarize } from './measure.mjs'

const clients = 12
const userOffset = Number(process.argv.find(arg => arg.startsWith('--user-offset='))?.split('=')[1] ?? 500)
assert.ok(Number.isInteger(userOffset) && userOffset >= 202 && userOffset + clients < 9999)
const firstDay = Number(process.argv.find(arg => arg.startsWith('--day='))?.split('=')[1] ?? 20)
assert.ok(Number.isInteger(firstDay) && firstDay >= 2 && firstDay <= 45)
assert.equal(sql("SELECT COUNT(*) FROM rental_order WHERE order_no LIKE 'HIST%'"), '100000')
const plan = Number(sql("SELECT id FROM protection_plan_version WHERE code='PREMIUM' AND retired_at IS NULL"))
assert.ok(plan, 'A premium plan must be available')
const users = await Promise.all(Array.from({ length: clients }, (_, i) => login('perfuser' + (userOffset + i))))
const admin = await login('admin', true)
const time = d => `${day(d)}T10:00:00+08:00`
const cars = sql(`SELECT id,current_store_id FROM vehicle WHERE id BETWEEN 1201 AND 1500 AND status='LISTED'
  AND NOT EXISTS(SELECT 1 FROM rental_order WHERE vehicle_id=vehicle.id AND status IN ('PENDING','APPROVED','RENTING'))
  ORDER BY id LIMIT ${clients}`).split(/\r?\n/).map(row => row.split('\t').map(Number))
assert.equal(cars.length, clients)

const results = []
async function batch(label, run, check) {
  const start = performance.now()
  const responses = await Promise.all(users.map(async (user, index) => {
    const sent = performance.now()
    const response = await run(user, index)
    const ms = performance.now() - sent
    check(response, index)
    return { response, ms }
  }))
  const { pass, limit, ...summary } = summarize(label, responses, (performance.now() - start) / 1000, null)
  results.push(summary)
  save('upgrade-baseline', { ...environment(), profile: 'one synchronized batch per operation', clients, results })
  console.log(JSON.stringify(summary))
  return responses.map(({ response }) => response)
}

for (const user of users) {
  if (!(await api('me/coupons', user)).some(coupon => coupon.code === 'NEW100')) {
    await api('me/coupons/NEW100/claim', user, {})
  }
}
const input = cars.map(([vehicleId, storeId]) => ({ vehicleId: String(vehicleId), pickupStoreId: storeId, returnStoreId: storeId,
  startAt: time(firstDay), endAt: time(firstDay + 7), protectionPlanId: plan, packageCode: 'WEEK', couponCode: 'NEW100' }))
const quotes = await batch('package-quote', (user, index) => api('quotes', user, input[index]), quote => {
  assert.equal(Number(quote.protectionPlanId), plan)
  assert.equal(quote.packageTerms.code, 'WEEK')
  assert.equal(quote.items.find(item => item.code === 'COUPON_DISCOUNT')?.amount, '-100.00')
  assert.ok(Number(quote.items.find(item => item.code === 'PACKAGE_DISCOUNT')?.amount) < 0)
})
const orders = await batch('package-book', (user, index) => api('orders', user,
  { ...input[index], quoteFingerprint: quotes[index].quoteFingerprint }), order => assert.equal(order.status, 'PENDING'))
for (const order of orders) await api(`admin/orders/${order.id}/decision`, admin, { decision: 'APPROVE' })
const changes = orders.map((_, index) => ({ kind: 'MODIFY', target: { startAt: time(firstDay + 1),
  endAt: time(firstDay + 8), returnStoreId: cars[index][1] } }))
const previews = await batch('modify-quote', (user, index) => api(`orders/${orders[index].id}/change-quotes`, user, changes[index]),
  preview => assert.ok(Date.parse(preview.validUntil) > Date.now() && preview.proposedQuote.quoteFingerprint))
const submissions = await batch('modify-submit', (user, index) => api(`orders/${orders[index].id}/changes`, user,
  { ...changes[index], orderVersion: previews[index].orderVersion, releaseConfirm: false,
    quoteFingerprint: previews[index].proposedQuote.quoteFingerprint }), change => assert.equal(change.status, 'PENDING'))
await batch('modify-approve', (_, index) => api(`admin/orders/${orders[index].id}/changes/${submissions[index].id}/decision`,
  admin, { decision: 'APPROVE' }), change => assert.equal(change.status, 'APPROVED'))

const returning = sql(`SELECT o.id,u.username,o.return_store_id FROM rental_order o JOIN user_account u ON u.id=o.user_id
  WHERE o.order_no REGEXP '^MSA1[1-4][0-9]$' AND o.status='RENTING' AND NOT EXISTS
    (SELECT 1 FROM self_handover s WHERE s.order_id=o.id AND s.status='PENDING_REVIEW') ORDER BY o.id LIMIT ${clients}`)
  .split(/\r?\n/).map(row => row.split('\t'))
assert.equal(returning.length, clients, 'Restore the isolated seed before rerunning the write baseline')
sql(`UPDATE store SET self_return=TRUE WHERE id IN (${returning.map(item => Number(item[2])).join(',')})`)
const owners = await Promise.all(returning.map(([, name]) => login(name)))
const photos = await Promise.all(owners.map(owner => uploadHandoverPhoto(owner, true)))
const requests = await batch('self-return-submit', (_, index) => api(`orders/${returning[index][0]}/self-return`, owners[index],
  { mileageKm: 300, energyLevel: '50%', condition: 'Performance fixture', parkingSpot: 'A-01', photoIds: [photos[index]] }),
  item => assert.equal(item.status, 'PENDING_REVIEW'))
await batch('self-return-review', (_, index) => api(`admin/orders/${returning[index][0]}/self-returns/${requests[index].id}/decision`,
  admin, { decision: 'APPROVE', maintenance: false }), item => assert.equal(item.status, 'APPROVED'))
assert.equal(Number(sql(`SELECT COUNT(*) FROM rental_order WHERE id IN (${returning.map(item => Number(item[0])).join(',')})
  AND status='RETURNED' AND final_bill_snapshot IS NOT NULL`)), clients)
