import { ApiError, request } from './client'
import type { Page } from './order'

export interface Favorite { vehicleId: number, createdAt: string }
export interface MemberReview {
  id: number
  orderId: number
  userId: number
  vehicleId: number
  rating: number
  content: string
  createdAt: string
}
export interface PointEntry { id: number, orderId: number, points: number, reason: string, createdAt: string }
export interface Points { total: number, entries: PointEntry[] }

export const listFavorites = () => request<Favorite[]>('/me/favorites')
export const addFavorite = (vehicleId: string) =>
  request<number>('/me/favorites/' + encodeURIComponent(vehicleId), { method: 'PUT' })
export const removeFavorite = (vehicleId: string) =>
  request<number>('/me/favorites/' + encodeURIComponent(vehicleId), { method: 'DELETE' })
export const getPoints = () => request<Points>('/me/points')
export const listMyReviews = () => request<MemberReview[]>('/me/reviews')
export const reviewOrder = (orderId: string, input: { rating: number, content: string }) =>
  request<MemberReview>('/orders/' + encodeURIComponent(orderId) + '/review',
    { method: 'POST', body: JSON.stringify(input) })
export function vehicleReviews(vehicleId: string, page = 1, size = 5) {
  const query = new URLSearchParams({ page: String(page), size: String(size) })
  return request<Page<MemberReview>>('/vehicles/' + encodeURIComponent(vehicleId) + '/reviews?' + query)
}

export function memberError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试'
  const messages: Record<string, string> = {
    ALREADY_REVIEWED: '该订单已经评价过，每笔订单只能评价一次。',
    REVIEW_NOT_ALLOWED: '仅已结算的本人订单可以评价。',
    INVALID_REVIEW: '请填写 1 至 500 字的评价内容。',
    VEHICLE_NOT_FOUND: '车辆不存在或已下架。',
    FORBIDDEN: '当前账号不能使用会员功能。',
    HTTP_400: '提交内容格式不正确，请检查后重试。',
  }
  return messages[error.code] || error.message
}
