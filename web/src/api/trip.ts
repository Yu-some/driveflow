import { ApiError, request } from './client'

export interface ServiceProgress { id: number; action: string; operatorId?: number; feedback?: string; createdAt: string }
export interface ServiceRequest {
  id: number; orderId: number; storeId: number; type: string; locationNote: string; description: string
  status: string; createdAt: string; updatedAt: string; progress: ServiceProgress[]; photoIds: string[]
}
export interface Trip {
  order: { id: string; orderNo: string; status: string; total: string; startDate: string; endDate: string }
  serverTime: string; returnAt: string; remainingSeconds: number; overdueSeconds: number
  estimatedAmount: string; returnStore: { id: number; name: string; phone: string }
  serviceRequests: ServiceRequest[]; timeModel: string
}

export function getTrip(id: string) {
  return request<Trip>('/orders/' + id + '/trip')
}
export function createServiceRequest(id: string, input: { type: string; locationNote: string; description: string; photoIds?: string[] }) {
  return request<ServiceRequest>('/orders/' + id + '/service-requests', {
    method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() }, body: JSON.stringify(input),
  })
}
export function listServiceRequests(status: string, page = 1, size = 20) {
  return request<{ items: ServiceRequest[]; page: number; size: number; total: number }>(
    `/admin/service-requests?status=${encodeURIComponent(status)}&page=${page}&size=${size}`)
}
export function decideServiceRequest(id: number, action: 'ACCEPT' | 'CLOSE', feedback: string) {
  return request<ServiceRequest>(`/admin/service-requests/${id}/decision`, {
    method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
    body: JSON.stringify({ action, feedback }),
  })
}
export function tripError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试。'
  const text: Record<string, string> = {
    INVALID_STATE: '只有本人当前在租、待结算或已结算的订单可以查看行程服务。', INVALID_SERVICE_TYPE: '请选择服务类型。',
    INVALID_SERVICE_REQUEST: '请填写位置说明和情况描述。',
  }
  return text[error.code] || error.message
}
