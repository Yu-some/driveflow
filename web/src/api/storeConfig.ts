import { ApiError, request } from './client'

export interface StoreLocation {
  id?: number
  city: string
  name: string
  address: string
  phone: string
  openHour: number
  closeHour: number
  capacities: number[]
  latitude: number | null
  longitude: number | null
  category: 'CITY' | 'AIRPORT' | 'RAILWAY'
  selfPickup: boolean
  selfReturn: boolean
  directions: string
}
export interface StoreFees {
  localFee: number | string
  remoteFee: number | string
}

export const saveStore = (input: StoreLocation) =>
  request<number>('/admin/stores', { method: 'POST', body: JSON.stringify(input) })

export const currentFees = () => request<StoreFees>('/admin/store-fees')

export const saveFees = (fees: StoreFees) =>
  request<StoreFees>('/admin/store-fees', { method: 'POST', body: JSON.stringify(fees) })

export function storeConfigError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试'
  const messages: Record<string, string> = {
    INVALID_HOURS: '营业时段不合法：关闭时间须晚于开始时间，且逐小时容量个数要与营业小时数一致。',
    INVALID_STORE: '门店不存在，或已有门店不允许修改所在城市。',
    ACTIVE_SLOTS: '该门店还有未完成的还车预约落在新的营业时段之外或超出新容量，请先处理预约再保存。',
    INVALID_STORE_LOCATION: '经纬度必须成对填写，或同时留空；纬度范围 -90 至 90，经度范围 -180 至 180。',
    HTTP_400: '请求格式或参数不正确。',
  }
  return messages[error.code] ?? error.message
}
