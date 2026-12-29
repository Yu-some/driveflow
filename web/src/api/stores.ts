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
  selfCheckout?: boolean
  selfReturn?: boolean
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
