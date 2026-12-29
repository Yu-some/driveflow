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
export type CouponStatus = 'AVAILABLE' | 'HELD' | 'USED'
export type CouponDisplayStatus = CouponStatus | 'INACTIVE' | 'EXPIRED' | 'NOT_STARTED'
export interface UserCoupon {
  id: number
  ruleId: number
  code: string
  name: string
  kind: 'AMOUNT' | 'RATE'
  value: number
  minSpend: number
  maxDiscount: number | null
  active: boolean
  validFrom: string | null
  validUntil: string | null
  status: CouponStatus
  displayStatus: CouponDisplayStatus
  eligibleNow: boolean
  orderId: number | null
  claimedAt: string
  heldAt: string | null
  usedAt: string | null
}

export const listFavorites = () => request<Favorite[]>('/me/favorites')
export const addFavorite = (vehicleId: string) =>
  request<number>('/me/favorites/' + encodeURIComponent(vehicleId), { method: 'PUT' })
export const removeFavorite = (vehicleId: string) =>
  request<number>('/me/favorites/' + encodeURIComponent(vehicleId), { method: 'DELETE' })
export const getPoints = () => request<Points>('/me/points')
export const listMyReviews = () => request<MemberReview[]>('/me/reviews')
export const listMyCoupons = () => request<UserCoupon[]>('/me/coupons')
export const claimCoupon = (code: string) =>
  request<UserCoupon>('/me/coupons/' + encodeURIComponent(code) + '/claim', { method: 'POST' })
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
    COUPON_NOT_FOUND: '优惠券规则不存在或已停用。',
    COUPON_INACTIVE: '该优惠券已停用。',
    COUPON_EXPIRED: '该优惠券不在有效期内。',
    ALREADY_CLAIMED: '这张券已经领取过了，每位用户每种券限领一张。',
    COUPON_NOT_OWNED: '还未领取这张优惠券。',
    COUPON_NOT_AVAILABLE: '这张券已被其他订单占用或已经使用。',
    COUPON_ORDER_MISMATCH: '优惠券与订单不匹配。',
    COUPON_THRESHOLD: '当前订单租金未达到该券的使用门槛。',
    COUPON_NOT_ELIGIBLE: '当前账号没有这张券的可用资格。',
    HTTP_400: '提交内容格式不正确，请检查后重试。',
  }
  return messages[error.code] || error.message
}
