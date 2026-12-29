import { ApiError, request } from './client'

export const labels = {
  PENDING: '待审核', APPROVED: '待取车', REJECTED: '已拒绝', CANCELLED: '已取消',
  EXPIRED: '已过期', RENTING: '在租', RETURNED: '待结算', SETTLED: '已结算',
}
export type State = keyof typeof labels
export interface Quote {
  pickupStoreId: number
  returnStoreId: number
  relocationFee: string
  rate: string
  ruleVersion: string
  quoteFingerprint: string
  dailyAmounts: string[]
  subtotal: string
  discount: string
  total: string
}
export interface Receipt { kind: string, occurredAt: string, mileageKm: number, condition: string, photoIds: string[] }
export interface Order {
  pickupStoreId: number
  returnStoreId: number
  relocationFee: string
  appointment?: import('./stores').Appointment
  id: string
  orderNo: string
  model: string
  vehicleId: string
  startDate: string
  endDate: string
  /** T16 时分订单的约定取还时刻（带偏移，北京时间）；旧自然日单为空 */
  startAt?: string | null
  endAt?: string | null
  orderVersion?: number
  status: State
  total: string
  quote: Quote
  reason?: string
  overdueAmount?: string
  paidAmount?: string
  settlement?: { receiptNo: string, paidAmount: string, paidAt: string }
  receipts?: Receipt[]
}
export interface Page<T> { items: T[], total: number }
export interface Dates { pickupStoreId?: number, returnStoreId?: number, vehicleId: string, startDate: string, endDate: string }
export function quote(input: Dates) {
  return request<Quote>('/quotes', { method: 'POST', body: JSON.stringify(input) })
}

// 同一个表单网络重试复用键，修改内容或收到成功响应后换键。
export function orderWriter() {
  let last = ''
  let key = ''
  return async (path: string, input: object) => {
    const body = JSON.stringify(input)
    if (last !== path + body) {
      key = crypto.randomUUID()
      last = path + body
    }
    const order = await request<Order>(path, { method: 'POST', headers: { 'Idempotency-Key': key }, body })
    last = ''
    return order
  }
}
export function orderError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试'
  const messages: Record<string, string> = {
    VEHICLE_UNAVAILABLE: '车辆未上架或所选日期不可用，请换车或调整租期。',
    SLOT_FULL: '时段已满或已过期，请改选。', SLOT_EXPIRED: '时段已结束，请刷新并选择新时段。',
    FEE_CHANGED: '异地还车费有变化，请刷新后重新确认。', NEXT_PICKUP_CONFLICT: '后续订单需要在原门店取车，请保留原门店。',
    ACTIVE_SLOTS: '已有未完成的预约，请保留相应时段和容量。', TRANSFER_CONFLICT: '请核实车辆位置及有效订单、调度申请。',
    INVALID_STATE: '订单状态已改变，请刷新后再试。',
    MILEAGE_BACKWARD: '归还里程不能小于出车里程，请核对后再提交。',
    INVALID_DATES: '请从今天起选择 1 至 90 天的租期。',
    INVALID_REASON: '请填写 1 至 300 字的原因。',
    PRICING_UNAVAILABLE: '门店尚未发布计价规则。',
  }
  return messages[error.code] || error.message
}
