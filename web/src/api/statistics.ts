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

export interface Bookings {
  total: number
  pending: number
  approved: number
  rejected: number
  cancelled: number
}
export interface StoreStat {
  bookings: Bookings
  storeId: number
  storeName: string
  city: string
  revenue: string
  settledCount: number
  rentingCount: number
  relocationCount: number
}
export interface StoreBoard {
  bookings: Bookings
  branches: StoreStat[]
  revenueTotal: string
  settledTotal: number
  rentingTotal: number
  relocationTotal: number
  asOf: string
}

export function statistics(startDate: string, endDate: string) {
  return request<Stats>('/admin/statistics?startDate=' + startDate + '&endDate=' + endDate)
}

// 分店台账：门店管理员只返回本店，总部返回全部门店；合计行等于各分店相加。
export function storeBoard(startDate: string, endDate: string) {
  return request<StoreBoard>('/admin/statistics/stores?startDate=' + startDate + '&endDate=' + endDate)
}