import { request } from './client'
import type { Page, State } from './order'

export interface Task { taskId: string, orderId: string, orderNo: string, createdAt: string }
export interface Process {
  currentNode?: string | null
  completedNodes: string[]
  instanceId: string
  history: { node: string, result: State, completedAt: string, handledBy?: string, reason?: string }[]
}
export function tasks(scope: string, page: number) {
  return request<Page<Task>>('/admin/tasks?scope=' + scope + '&size=10&page=' + page)
}
export function processFor(id: string) {
  return request<Process>('/admin/orders/' + id + '/process')
}
