import { request, sessionToken } from './client'
import type { Order } from './order'

export function settle(orderId: string) {
  const key = crypto.randomUUID()
  return request<Order>('/admin/orders/' + orderId + '/settle', {
    method: 'POST',
    headers: { 'Idempotency-Key': key },
  })
}

export async function billPdf(orderId: string) {
  const res = await fetch(`/api/v1/orders/${orderId}/bill.pdf`, {
    headers: { Authorization: 'Bearer ' + sessionToken() },
  })
  if (!res.ok) throw new Error('账单下载失败')
  return await res.blob()
}
