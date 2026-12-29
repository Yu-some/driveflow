import { request } from './client'
import type { Order } from './order'

export interface HandoverInput {
  maintenance?: boolean
  mileageKm: number
  condition: string
  photoIds: string[]
  energyLevel?: string
}

// 每次提交生成新的幂等键；同一意图的网络重试应保留原键，后端按键去重。
function writer(path: string, input: HandoverInput) {
  const key = crypto.randomUUID()
  return request<Order>(path, {
    method: 'POST',
    headers: { 'Idempotency-Key': key },
    body: JSON.stringify(input),
  })
}

export const checkout = (orderId: string, input: HandoverInput) =>
  writer('/admin/orders/' + orderId + '/checkout', input)

export const returnCar = (orderId: string, input: HandoverInput) =>
  writer('/admin/orders/' + orderId + '/return', input)
