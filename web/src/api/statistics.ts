import { request } from './client'

export interface StatsDay { date: string, amount: string }
export interface Rank { model: string, count: number }
export interface Stats {
  revenueByDay: StatsDay[]
  utilization: number | null
  popularModels: Rank[]
  asOf: string
  rentingCount: number
}

export function statistics(startDate: string, endDate: string) {
  return request<Stats>('/admin/statistics?startDate=' + startDate + '&endDate=' + endDate)
}
