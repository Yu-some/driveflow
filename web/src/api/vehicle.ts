import { ApiError, request } from './client'
import type { Page } from './order'

export interface Vehicle {
  id: string
  model: string
  category: string
  brand: string
  seats: number
  dailyPrice: string
  energy: string
  gearbox: string
  luggageL: number
  totalPrice?: string | null
  sameModelCount?: number | null
  imageIds: string[]
}
export interface Day { date: string, available: boolean }

export const today = () => new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10)
export const plus = (day: string, n: number) => new Date(Date.parse(day) + n * 86400000).toISOString().slice(0, 10)
export const categories = ['全部车型', '经济型', '舒适型', 'SUV', '商务型', '新能源']
export const energies = [['PETROL', '燃油'], ['HYBRID', '混动'], ['EV', '纯电']] as const
export const gearboxes = [['AUTO', '自动挡'], ['MANUAL', '手动挡']] as const
export const energyLabel = (value?: string) => energies.find(([code]) => code === value)?.[1] || '燃油'
export const gearboxLabel = (value?: string) => gearboxes.find(([code]) => code === value)?.[1] || '自动挡'
export const samples: Record<string, [number,string]> = {
  '青屿 S7': [0,'1.5T'], '逐光 E5': [1,'2.0T'], '远川 X9': [2,'2.0T'],
  '白沙 03': [3,'1.2T'], '微澜 GT': [4,'纯电'], '林境 R6': [5,'混动'],
}
export const vehicle = (id: string) => request<Vehicle>('/vehicles/' + encodeURIComponent(id))
export function calendar(id: string, start: string, trip: { pickupStoreId?: number; returnStoreId?: number }) {
  const query = new URLSearchParams({ startDate: start, endDate: plus(start, 21) })
  if (trip.pickupStoreId !== undefined) query.set('pickupStoreId', String(trip.pickupStoreId))
  if (trip.returnStoreId !== undefined) query.set('returnStoreId', String(trip.returnStoreId))
  return request<Day[]>('/vehicles/' + encodeURIComponent(id) + '/calendar?' + query)
}

export function timedCalendar(id: string, startAt: string, endAt: string,
  trip: { pickupStoreId?: number; returnStoreId?: number }) {
  const query = new URLSearchParams({ startAt, endAt })
  if (trip.pickupStoreId !== undefined) query.set('pickupStoreId', String(trip.pickupStoreId))
  if (trip.returnStoreId !== undefined) query.set('returnStoreId', String(trip.returnStoreId))
  return request<{ available: boolean }>('/vehicles/' + encodeURIComponent(id) + '/calendar/timed?' + query)
}

export interface FleetQuery {
  startDate?: string
  endDate?: string
  startAt?: string
  endAt?: string
  pickupStoreId: string
  returnStoreId: string
  energy?: string
  gearbox?: string
  minSeats?: number
  minLuggage?: number
}

export async function fleet(query: FleetQuery) {
  const cars: Vehicle[] = []
  for (let page = 1; ; page++) {
    const params = new URLSearchParams({
      pickupStoreId: query.pickupStoreId, returnStoreId: query.returnStoreId,
      size: '100', page: String(page),
    })
    if (query.startAt && query.endAt) {
      params.set('startAt', query.startAt)
      params.set('endAt', query.endAt)
    } else if (query.startDate && query.endDate) {
      params.set('startDate', query.startDate)
      params.set('endDate', query.endDate)
    }
    if (query.energy) params.set('energy', query.energy)
    if (query.gearbox) params.set('gearbox', query.gearbox)
    if (query.minSeats) params.set('minSeats', String(query.minSeats))
    if (query.minLuggage) params.set('minLuggage', String(query.minLuggage))
    const batch = await request<Page<Vehicle>>('/vehicles?' + params)
    cars.push(...batch.items)
    if (cars.length >= batch.total || !batch.items.length) return cars
  }
}

export const statuses = [
  ['DRAFT', '草稿'], ['LISTED', '已上架'], ['MAINTENANCE', '维保中'], ['OFFLINE', '已下架'],
] as const

export interface AdminVehicle extends Vehicle {
  homeStoreId: number
  currentStoreId: number
  plateNo: string
  status: string
}
export interface VehicleInput {
  storeId?: number
  plateNo: string
  brand: string
  model: string
  category: string
  seats: number
  dailyPrice: string
  status: string
  energy: string
  gearbox: string
  luggageL: number
  imageIds: string[]
}

export function adminFleet(status: string, page: number) {
  const params = new URLSearchParams({ page: String(page), size: '10' })
  if (status) params.set('status', status)
  return request<Page<AdminVehicle>>('/admin/vehicles?' + params)
}
export function createVehicle(input: VehicleInput) {
  return request<AdminVehicle>('/admin/vehicles', { method: 'POST', body: JSON.stringify(input) })
}
export function patchVehicle(id: string, input: Partial<VehicleInput>) {
  return request<AdminVehicle>('/admin/vehicles/' + encodeURIComponent(id),
    { method: 'PATCH', body: JSON.stringify(input) })
}
export function vehicleError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试'
  const messages: Record<string, string> = {
    PLATE_TAKEN: '车牌号已存在，请核对后重试。',
    VEHICLE_BUSY: '该车仍有待取车或在租订单，请先处理订单再下架或转维保。',
    INVALID_IMAGE: '车图编号不可用，请重新关联。',
    VEHICLE_NOT_FOUND: '车辆不存在，请刷新列表。',
    EMPTY_PATCH: '请至少修改一项内容。',
    INVALID_RULE: '计价规则不合法，请检查周末系数、折扣档位与时分参数。',
    PRICING_UNAVAILABLE: '尚未发布计价规则。',
    INVALID_FILTER: '筛选条件不正确。',
    INVALID_PROTECTION_PLAN: '所选保障方案已停用，请重新选择。',
    PLAN_NOT_ACTIVE: '该方案版本已停用，请刷新列表。',
    HTTP_400: '请求格式或参数不正确。',
  }
  return messages[error.code] || error.message
}
