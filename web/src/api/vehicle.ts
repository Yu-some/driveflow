import { request } from './client'
import type { Page } from './order'

export interface Vehicle {
  id: string
  model: string
  category: string
  brand: string
  seats: number
  dailyPrice: string
  imageIds: string[]
}
export interface Day { date: string, available: boolean }

export const today = () => new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10)
export const plus = (day: string, n: number) => new Date(Date.parse(day) + n * 86400000).toISOString().slice(0, 10)
export const categories = ['全部车型', '经济型', '舒适型', 'SUV', '商务型', '新能源']
export const samples: Record<string, [number,string]> = {
  '青屿 S7': [0,'1.5T'], '逐光 E5': [1,'2.0T'], '远川 X9': [2,'2.0T'],
  '白沙 03': [3,'1.2T'], '微澜 GT': [4,'纯电'], '林境 R6': [5,'混动'],
}
export const vehicle = (id: string) => request<Vehicle>('/vehicles/' + encodeURIComponent(id))
export const calendar = (id: string, start: string) =>
  request<Day[]>('/vehicles/' + encodeURIComponent(id) + '/calendar?startDate=' + start + '&endDate=' + plus(start,21))

export async function fleet(startDate: string, endDate: string) {
  const cars: Vehicle[] = []
  for (let page = 1; ; page++) {
    const params = new URLSearchParams({ startDate, endDate, size: '100', page: String(page) })
    const batch = await request<Page<Vehicle>>('/vehicles?' + params)
    cars.push(...batch.items)
    if (cars.length >= batch.total || !batch.items.length) return cars
  }
}
