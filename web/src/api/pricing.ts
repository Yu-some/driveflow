import { request } from './client'

export interface Tier { minDays: number, rate: number }
export interface Rule { versionNo: number, weekendRate: number, tiers: Tier[] }

export const rule = () => request<Rule>('/admin/pricing-rules')

export function publish(input: { weekendRate: number, tiers: Tier[] }) {
  return request<Rule>('/admin/pricing-rules', { method: 'PUT', body: JSON.stringify(input) })
}
