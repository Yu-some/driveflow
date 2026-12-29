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
}
export interface PreviewQuery {
  vehicleId: string
  startDate: string
  endDate: string
  pickupStoreId?: number
  returnStoreId?: number
  protectionPlanId?: number | null
}

/** B 的试算入口，比 POST /quotes 多一个保障方案编号。 */
export function previewQuote(input: PreviewQuery) {
  return request<Quote>('/pricing/quotes', { method: 'POST', body: JSON.stringify(input) })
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
