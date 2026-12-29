import { request } from './client'
import type { Page, State } from './order'

export type TaskKind = 'RESERVATION' | 'MODIFY' | 'EXTEND'
export type TaskScope = 'PENDING' | 'DONE'
export interface Task { taskId: string, orderId: string, orderNo: string, createdAt: string,
  status?: string, validUntil?: string | null }
export interface Process {
  currentNode?: string | null
  completedNodes: string[]
  instanceId: string
  history: { node: string, result: State, completedAt: string, handledBy?: string, reason?: string }[]
}
export function tasks(scope: TaskScope, page: number, kind: TaskKind = 'RESERVATION') {
  const params = new URLSearchParams({ scope, size: '10', page: String(page) })
  if (kind === 'RESERVATION') return request<Page<Task>>('/admin/tasks?' + params)
  params.set('kind', kind)
  return request<Page<Task>>('/admin/orders/change-tasks?' + params)
}
export function processFor(id: string) {
  return request<Process>('/admin/orders/' + id + '/process')
}
