import { ApiError, request } from './client'

export interface TransferItem {
  id: number
  vehicleId: number
  plateNo: string
  model: string
  category: string
  fromStoreId: number
  toStoreId: number
  status: string
  dispatchedBy?: number | null
  dispatchedByName?: string | null
  dispatchedAt?: string | null
  arrivedBy?: number | null
  arrivedByName?: string | null
  arrivedAt?: string | null
  receivedBy?: number | null
  receivedByName?: string | null
  receivedAt?: string | null
  movedAt?: string | null
  inboundStatus?: string | null
  inspectionNote?: string | null
}

export interface TransferRequest {
  id: number
  requestingStoreId: number
  model: string
  quantity: number
  expectedArrivalAt: string
  reason: string
  status: string
  createdBy: number
  createdByName?: string | null
  createdAt: string
  reviewedBy?: number | null
  reviewedByName?: string | null
  reviewedAt?: string | null
  reviewNote?: string | null
  items: TransferItem[]
}

export interface TransferBoard {
  requests: TransferRequest[]
  models: string[]
}

export interface TransferCandidate {
  vehicleId: number
  plateNo: string
  brand: string
  model: string
  category: string
  homeStoreId: number
  currentStoreId: number
}

export interface TransferRequestInput {
  model: string
  quantity: number
  expectedArrivalAt: string
  reason: string
}

export interface TransferInboundInput {
  status: string
  note: string
}

export const transferRequestStatusLabels: Record<string, string> = {
  PENDING: '待总部匹配',
  APPROVED: '执行中',
  COMPLETED: '已完成',
  REJECTED: '已驳回',
}

export const transferItemStatusLabels: Record<string, string> = {
  MATCHED: '待调出店发车',
  DISPATCHED: '已发车，待确认到店',
  ARRIVED: '已到店，待检查入库',
  COMPLETED: '已入库',
  PENDING: '待总部确认',
  REJECTED: '已拒绝',
}

export function listTransferRequests() {
  return request<TransferBoard>('/admin/transfer-requests')
}

export function createTransferRequest(input: TransferRequestInput) {
  return request<TransferRequest>('/admin/transfer-requests', {
    method: 'POST',
    headers: { 'Idempotency-Key': crypto.randomUUID() },
    body: JSON.stringify(input),
  })
}

export function listTransferCandidates(requestId: number) {
  return request<TransferCandidate[]>('/admin/transfer-requests/' + requestId + '/candidates')
}

export function approveTransferRequest(requestId: number, vehicleIds: number[]) {
  return request<TransferRequest>('/admin/transfer-requests/' + requestId + '/decision', {
    method: 'POST',
    headers: { 'Idempotency-Key': crypto.randomUUID() },
    body: JSON.stringify({ approve: true, vehicleIds, note: '' }),
  })
}

export function rejectTransferRequest(requestId: number, note: string) {
  return request<TransferRequest>('/admin/transfer-requests/' + requestId + '/decision', {
    method: 'POST',
    headers: { 'Idempotency-Key': crypto.randomUUID() },
    body: JSON.stringify({ approve: false, vehicleIds: [], note }),
  })
}

export function dispatchTransfer(requestId: number, itemId: number) {
  return request<TransferRequest>('/admin/transfer-requests/' + requestId + '/items/' + itemId + '/dispatch', {
    method: 'POST',
    headers: { 'Idempotency-Key': crypto.randomUUID() },
  })
}

export function receiveTransfer(requestId: number, itemId: number) {
  return request<TransferRequest>('/admin/transfer-requests/' + requestId + '/items/' + itemId + '/receive', {
    method: 'POST',
    headers: { 'Idempotency-Key': crypto.randomUUID() },
  })
}

export function inboundTransfer(requestId: number, itemId: number, input: TransferInboundInput) {
  return request<TransferRequest>('/admin/transfer-requests/' + requestId + '/items/' + itemId + '/inbound', {
    method: 'POST',
    headers: { 'Idempotency-Key': crypto.randomUUID() },
    body: JSON.stringify(input),
  })
}

export function transferError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试。'
  const messages: Record<string, string> = {
    INVALID_ARRIVAL_TIME: '期望到店时间必须晚于当前时间。',
    INVALID_VEHICLE_COUNT: '请选择与申请数量相同的车辆，且不能重复。',
    TRANSFER_CONFLICT: '车辆状态已变化，请刷新后重试；匹配车辆须在售、无有效订单且未被其他调拨占用。',
    INVALID_STATE: '当前状态不允许此操作，请刷新后重试。',
    INVALID_INBOUND_STATUS: '入库后车辆状态只能是已上架、维保中或已下架。',
    TRANSFER_REQUEST_NOT_FOUND: '调拨申请不存在，请刷新。',
    TRANSFER_REQUEST_ITEM_NOT_FOUND: '调拨车辆不存在，请刷新。',
    REJECT_REASON_REQUIRED: '请填写驳回原因。',
    STORE_REQUIRED: '只有门店管理员可以发起调入申请。',
    FORBIDDEN: '没有权限处理该调拨步骤。',
    HTTP_400: '提交内容不符合要求，请检查车型、数量、期望到店时间和原因。',
  }
  return messages[error.code] || error.message || '操作失败，请稍后重试。'
}
