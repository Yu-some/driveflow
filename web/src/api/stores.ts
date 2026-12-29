import { ref, onMounted } from 'vue'
import { request } from './client'

export interface Store {
  id: number
  city: string
  name: string
  address: string
  phone: string
  openHour: number
  closeHour: number
  capacities: number[]
  latitude?: number | null
  longitude?: number | null
  category?: 'CITY' | 'AIRPORT' | 'RAILWAY'
  selfPickup?: boolean
  selfReturn?: boolean
  directions?: string | null
}
export const storeCategories = [['CITY', '城市门店'], ['AIRPORT', '机场店'], ['RAILWAY', '高铁站店']] as const
export const storeCategoryLabel = (value?: string) =>
  storeCategories.find(([code]) => code === value)?.[1] || '城市门店'
export const hasCoords = (s: Store) => typeof s.latitude === 'number' && typeof s.longitude === 'number'
export function distanceKm(lat1: number, lng1: number, lat2: number, lng2: number) {
  const rad = Math.PI / 180
  const a = Math.sin((lat2 - lat1) * rad / 2) ** 2
    + Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin((lng2 - lng1) * rad / 2) ** 2
  return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
}
/** 导航链接使用虚构网点坐标或名称搜索，不在服务端保存用户实时位置。 */
export function navigationUrl(s: Store) {
  return hasCoords(s)
    ? `https://uri.amap.com/marker?position=${s.longitude},${s.latitude}&name=${encodeURIComponent(s.name)}`
    : `https://uri.amap.com/search?keyword=${encodeURIComponent(s.city + s.name + s.address)}`
}
export interface Appointment {
  id: number
  storeId: number
  appointmentDate: string
  startHour: number
  abnormal: boolean
  note: string
  fee: string
  status: 'PENDING' | 'APPROVED' | 'CANCELLED' | 'REJECTED' | 'COMPLETED' | 'EXPIRED'
  reason?: string
}
export const appointmentLabels = {
  PENDING: '待审核', APPROVED: '已通过', CANCELLED: '已撤销', REJECTED: '已拒绝', COMPLETED: '已完成', EXPIRED: '已过期',
}
export const hourText = (h: number) => String(h).padStart(2, '0') + ':00'
export interface StoreAvailability { storeId: number, availableCars: number }
export function storeAvailability(query: {
  startDate?: string, endDate?: string, startAt?: string, endAt?: string, returnStoreId?: string,
}) {
  const params = new URLSearchParams()
  if (query.startAt && query.endAt) { params.set('startAt', query.startAt); params.set('endAt', query.endAt) }
  else if (query.startDate && query.endDate) { params.set('startDate', query.startDate); params.set('endDate', query.endDate) }
  if (query.returnStoreId) params.set('returnStoreId', query.returnStoreId)
  return request<StoreAvailability[]>('/stores/availability?' + params)
}
export function useStores() {
  const stores = ref<Store[]>([])
  const storeError = ref('')
  async function reload() {
    storeError.value = ''
    try { stores.value = await request<Store[]>('/stores') }
    catch { storeError.value = '门店加载失败，请刷新重试。' }
  }
  const name = (id: number) => stores.value.find(s => s.id === id)?.name ?? '门店 ' + id
  onMounted(reload)
  return { stores, name, storeError, reload }
}
