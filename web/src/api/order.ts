import { ApiError, request, sessionToken } from './client'

export const labels = {
  PENDING: '待审核', APPROVED: '待取车', REJECTED: '已拒绝', CANCELLED: '已取消',
  EXPIRED: '已过期', RENTING: '在租', RETURNED: '待结算', SETTLED: '已结算',
}
export type State = keyof typeof labels
export interface QuoteItem { code: string, label: string, quantity: string, unitPrice: string, amount: string }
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
  items?: QuoteItem[]
  payable?: string
  deposit?: string | null
  protectionPlanId?: number | null
  protectionPlan?: string | null
  protectionTerms?: string | null
  usedPoints?: number
  pointsDiscount?: string
}
export interface Receipt { kind: string, occurredAt: string, mileageKm: number, condition: string, energyLevel?: string | null, photoIds: string[], swapChangeId?: number | null }
export interface PickupGuide {
  orderId: number
  pickupSpot: string
  pickupInstructions?: string | null
  updatedAt: string
}
export const pickupGuide = (orderId: string) =>
  request<PickupGuide>('/orders/' + encodeURIComponent(orderId) + '/pickup-instructions')
export const savePickupGuide = (orderId: string, input: { pickupSpot: string, pickupInstructions?: string }) =>
  request<PickupGuide>('/admin/orders/' + encodeURIComponent(orderId) + '/pickup-instructions',
    { method: 'PATCH', body: JSON.stringify(input) })
export async function contractPdf(orderId: string, version?: number) {
  const res = await fetch(`/api/v1/orders/${orderId}/contract.pdf${version ? '?version=' + version : ''}`, {
    headers: { Authorization: 'Bearer ' + sessionToken() },
  })
  if (!res.ok) throw new Error('合同下载失败')
  return await res.blob()
}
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
  /** 约定取还时刻（带偏移，北京时间）；新单均为分时订单 */
  startAt: string
  endAt: string
  orderVersion?: number
  selfReturnPending?: boolean
  vehicleInRepair?: boolean
  status: State
  total: string
  quote: Quote
  couponCode?: string
  reason?: string
  overdueAmount?: string
  paidAmount?: string
  settlement?: { receiptNo: string, paidAmount: string, paidAt: string }
  receipts?: Receipt[]
  originalRentAmount?: string | null
  earlyReturnRefund?: string | null
  earlyRefundRequested?: boolean
}
export interface EarlyReturnRefund {
  orderId: string
  requested: boolean
  applied: boolean
  originalRentAmount: string
  rentAmount: string
  refundAmount: string
  actualReturnAt?: string | null
  message: string
}
export interface Page<T> { items: T[], total: number }
export interface Dates {
  pickupStoreId?: number, returnStoreId?: number, vehicleId: string, protectionPlanId?: number,
  startAt: string, endAt: string, couponCode?: string, packageCode?: string, usePoints?: boolean,
}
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
    VEHICLE_UNAVAILABLE: '车辆未上架或所选时段不可用，请换车或调整租期。',
    SLOT_FULL: '时段已满或已过期，请改选。', SLOT_EXPIRED: '时段已结束，请刷新并选择新时段。',
    FEE_CHANGED: '异地还车费有变化，请刷新后重新确认。', NEXT_PICKUP_CONFLICT: '后续订单需要在原门店取车，请保留原门店。',
    ACTIVE_SLOTS: '已有未完成的预约，请保留相应时段和容量。', TRANSFER_CONFLICT: '请核实车辆位置及有效订单、调度申请。',
    INVALID_STATE: '订单状态已改变，请刷新后再试。',
    MILEAGE_BACKWARD: '归还里程不能小于出车里程，请核对后再提交。',
    INVALID_TIME_RANGE: '请按半小时选择起止时刻，租期需在 30 分钟至 90 天之间，且取车时刻须在将来。',
    OUTSIDE_BUSINESS_HOURS: '取车或还车时刻不在门店营业时间内，请调整时刻或门店。',
    LICENSE_REQUIRED: '尚未完成驾驶资格认证或认证未通过，请先完成认证。',
    LICENSE_EXPIRED: '驾驶证已过期，请更新认证后再预约。',
    LICENSE_CLASS_MISMATCH: '准驾车型不符：手动挡车辆需 C1，自动挡车辆支持 C1/C2，请更换车辆或更新认证。',
    LICENSE_NOT_YET_VALID: '驾驶证尚未生效，生效日期需不晚于取车日，请检查资格认证。',
    RENEWAL_LICENSE_REQUIRED: '驾驶资格必须覆盖整个租期且准驾车型相符（手动挡需 C1），请更新资格后再申请变更。',
    CHANGE_PAYMENT_FAILED: '模拟差额补退失败，原订单和还车预约已保留，可重新审核。',
    CHANGE_APPOINTMENTS_CHANGED: '待释放的还车预约有变化，请拒绝原申请后由租车人重新确认提交。',
    CHANGE_QUOTE_EXPIRED: '变更报价已过期，请由租车人重新试算并提交。',
    INVALID_PROTECTION_PLAN: '所选保障方案已停用，请刷新后选择其他方案。',
    INVALID_PACKAGE: '所选套餐已不可用，请刷新后重新选择。',
    PACKAGE_NOT_ELIGIBLE: '当前租期未达到所选套餐的完整日门槛。',
    CHANGE_PACKAGE_NOT_ELIGIBLE: '新租期未达到原套餐的完整日门槛，请调整行程。',
    COUPON_NOT_ELIGIBLE: '此优惠券当前不可用，请重新选择或取消用券。',
    COUPON_NOT_AVAILABLE: '此优惠券已被其他订单使用或占用，请重新选择。',
    COUPON_NOT_OWNED: '此券不在你的券包中，请重新选择。',
    COUPON_EXPIRED: '优惠券已过期，请重新选择。',
    COUPON_INACTIVE: '优惠券已停用，请重新选择。',
    INVALID_COUPON: '优惠券当前不可用，请重新选择。',
    COUPON_THRESHOLD: '本次租金未满足所选优惠券的使用条件。',
    CHANGE_COUPON_EXCEEDS_RENT: '新行程的租金低于原券抵扣金额，请调整行程后再试。',
    POINTS_NOT_ENOUGH: '可用积分不足 10,000，暂不能使用积分抵扣。',
    POINTS_NOT_ELIGIBLE: '请使用租车用户账号登录后使用积分抵扣。',
    POINTS_AMOUNT_MISMATCH: '积分抵扣金额与当前规则不一致，请重新试算。',
    PAYMENT_REQUIRED: '尚未完成首次付款或押金冻结，请先到收银台办理。',
    INVALID_PAYMENT_CHANNEL: '请选择支持的模拟付款渠道。',
    PAYMENT_SESSION_NOT_FOUND: '付款二维码不存在，请重新生成。',
    PAYMENT_QR_EXPIRED: '付款二维码已过期，请刷新后重新扫码。',
    PAYMENT_SESSION_INVALID: '付款二维码已失效，请刷新后重新扫码。',
    PAY_VIA_CASHIER: '租后赔偿补款请到收银台选择渠道并扫码支付。',
    CASE_REQUIRED: '请选择需要补款的租后事项。',
    CASE_NOT_FOUND: '租后事项不存在，请刷新页面后再试。',
    PAYMENT_AMOUNT_CHANGED: '应付金额已变化，请刷新二维码后重新扫码。',
    ALREADY_PAID: '该订单已支付，请刷新收银台。',
    NOTHING_DUE: '当前没有需要支付的金额。',
    NOT_EARLY: '当前未早于约定归还时间，不能申请提前还车退款。',
    ORDER_VERSION_CHANGED: '订单已发生变化，请刷新后重新确认。',
    PRICE_CHANGED: '报价已更新，请重新试算并确认。',
    RELEASE_CONFIRM_REQUIRED: '请先确认释放受影响的还车预约并重新预约。',
    CHANGE_PENDING: '该订单已有一笔待处理的改单、续租或换车申请，请等待处理。',
    ONLY_TIMED_ORDER: '改单、续租与换车仅适用于时分预约订单。',
    INVALID_TARGET: '目标行程或车辆不合法，请检查输入。',
    VEHICLE_DOWNGRADE: '替代车辆不得低于原车日租价。',
    SELF_CHECKOUT_UNSUPPORTED: '该取车门店未开通自助取车，请走人工办理。',
    SELF_RETURN_UNSUPPORTED: '该还车门店未开通自助还车，请走人工办理。',
    SELF_RETURN_PENDING: '自助还车复核中，暂不能重复提交、续租、改约或换车。',
    RETURN_EVIDENCE_CHANGED: '车辆、门店或订单版本已变更，请先核对还车凭证，必要时退回补交。',
    EXTEND_FIRST: '预约时间超过合同截止时间，请先续租。',
    INCIDENT_PENDING: '事故或故障工单尚未关闭，请完成责任认定后再结算。',
    CASE_UNCONFIRMED: '请等待用户确认赔偿金额或提交申诉。',
    DAMAGE_EVIDENCE_REQUIRED: '请先选择本订单的交接照片作为车损证据。',
    INVALID_ENERGY_LEVEL: '油量/电量请填写 0 至 100 的数字或百分比。',
    INVALID_SELF_HANDOVER: '请填写里程、车况并上传至少一张凭证照片。',
    INVALID_PICKUP_GUIDE: '请填写 1 至 120 字的取车车位，操作指引不超过 500 字。',
    PICKUP_GUIDE_LOCKED: '完成付款后即可查看订单级取车指引。',
    BALANCE_UNPAID: '差额未结清，请先补款后再确认结算。',
    AFTER_RENTAL_PENDING: '租后事项尚未结清，请检查用户确认、申诉、赔偿补款或豁免进度。',
    INVOICE_ALREADY_REQUESTED: '该结算单已有待处理或已开具的发票申请，不能重复申请。',
    BILL_CHANGED: '账单号已变化，请刷新后重新确认。',
    ORDER_VERSION_REQUIRED: '请刷新账单后确认付款。',
    SWAP_EVIDENCE_REQUIRED: '换车须分别登记两辆车的里程、车况和照片。旧提议可撤回后重新提交。',
    INVALID_REASON: '请填写 1 至 300 字的原因。',
    PRICING_UNAVAILABLE: '门店尚未发布计价规则。',
  }
  return messages[error.code] || error.message
}

export function earlyReturnRefund(orderId: string) {
  return request<EarlyReturnRefund>('/orders/' + orderId + '/early-return-refund', {
    method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
  })
}
