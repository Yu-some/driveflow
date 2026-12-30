import { request } from './client'

export interface Tier { minDays: number, rate: number }
export interface Plan { id: number, code: string, name: string, dailyFee: number, deductible: number, terms: string }
export interface Rule {
  versionNo: number
  weekendRate: number
  tiers: Tier[]
  hourRate: number
  overdueHourRate: number
  graceMinutes: number
  prepMinutes: number
  prepFee: number
  protectionPlans: Plan[]
}

export const rule = () => request<Rule>('/admin/pricing-rules')
export type RateVersion = Omit<Rule, 'protectionPlans'>
export const rateHistory = () => request<RateVersion[]>('/admin/pricing-rules/versions')
export const bookingOffers = () => request<Pick<Rule, 'protectionPlans'>>('/offers')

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
export interface PreviewQuery {
  vehicleId: string
  startDate?: string
  endDate?: string
  startAt?: string
  endAt?: string
  pickupStoreId?: number
  returnStoreId?: number
  protectionPlanId?: number | null
  packageCode?: string
  couponCode?: string
  usePoints?: boolean
}

/** B 的试算入口：传日期按自然日，或传带偏移的半小时时刻按 T16/T19 分段计费。 */
export function previewQuote(input: PreviewQuery) {
  return request<Quote>('/pricing/quotes', { method: 'POST', body: JSON.stringify(input) })
}

export interface ChangeLine { code: string, label: string, before: string, after: string, delta: string }
export interface ChangeQuote {
  kind: 'MODIFY' | 'EXTEND'
  ruleVersion: string
  validUntil: string
  original: Quote
  next: Quote
  delta: string
  newTotal: string
  lines: ChangeLine[]
}
export interface ChangePreviewQuery {
  kind: 'MODIFY' | 'EXTEND'
  vehicleId: string
  /** 订单已保存的成交快照。 */
  original: Quote
  originalEndAt?: string
  newStartAt?: string
  newEndAt: string
  returnStoreId?: number
  protectionPlanId?: number | null
}
/** 改单/续租差价试算。有效期内的报价指纹才可用于 A 的变更提交。 */
export function previewChange(input: ChangePreviewQuery) {
  return request<ChangeQuote>('/pricing/change-quotes', { method: 'POST', body: JSON.stringify(input) })
}

export function publish(input: {
  weekendRate: number, tiers: Tier[], hourRate: number, overdueHourRate: number,
  graceMinutes: number, prepMinutes: number, prepFee: number,
}) {
  return request<Rule>('/admin/pricing-rules', { method: 'PUT', body: JSON.stringify(input) })
}

export interface PlanVersion {
  id: string
  code: string
  name: string
  versionNo: number
  dailyFee: string
  deductible: string
  terms: string
  status: 'ACTIVE' | 'RETIRED'
  retiredAt: string | null
}

export const planVersions = () => request<PlanVersion[]>('/admin/protection-plans')

export function publishPlan(input: { code: string, name: string, dailyFee: number, deductible: number, terms: string }) {
  return request<PlanVersion>('/admin/protection-plans', { method: 'POST', body: JSON.stringify(input) })
}

export function retirePlan(id: string) {
  return request<PlanVersion>('/admin/protection-plans/' + encodeURIComponent(id) + '/retire', { method: 'POST' })
}

export interface RentalPackage {
  id: number
  code: string
  name: string
  minDays: number
  discountRate: number
  stackOrder: number
  active: boolean
}
export interface CouponRule {
  id: number
  code: string
  name: string
  kind: 'AMOUNT' | 'RATE'
  value: number
  minSpend: number
  maxDiscount: number | null
  stackOrder: number
  active: boolean
  validFrom: string | null
  validUntil: string | null
}
export interface PromotionCatalog { packages: RentalPackage[], coupons: CouponRule[] }
/** 公开的生效套餐与优惠规则，用于周租/月租展示与订单选券。 */
export const promotions = () => request<PromotionCatalog>('/promotions')
export const adminPromotions = () => request<PromotionCatalog>('/admin/promotions')
export function savePackage(input: Omit<RentalPackage, 'id'>) {
  return request<RentalPackage>('/admin/promotions/packages', { method: 'PUT', body: JSON.stringify(input) })
}
export function saveCoupon(input: Omit<CouponRule, 'id'>) {
  return request<CouponRule>('/admin/promotions/coupons', { method: 'PUT', body: JSON.stringify(input) })
}
