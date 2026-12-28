import { request } from './client'
import type { Order } from './order'

export function settle(orderId: string) {
  const key = crypto.randomUUID()
  return request<Order>('/admin/orders/' + orderId + '/settle', {
    method: 'POST',
    headers: { 'Idempotency-Key': key },
  })
}
