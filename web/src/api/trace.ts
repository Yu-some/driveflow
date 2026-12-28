import { request } from './client'

export interface TraceEvent {
  seq: number
  action: string
  beforeStatus?: string
  afterStatus: string
  actorRole: string
  actorLabel: string
  createdAt: string
  reason?: string
}

export function events(orderId: string, admin: boolean) {
  return request<TraceEvent[]>((admin ? '/admin' : '') + '/orders/' + orderId + '/events')
}
