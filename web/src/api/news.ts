import { ApiError, request } from './client'
import type { Page } from './order'

export type NewsCategory = 'NEWS' | 'PROMOTION'
export type NewsStatus = 'DRAFT' | 'PUBLISHED' | 'WITHDRAWN'

export interface News {
  id: string
  title: string
  body: string
  category: NewsCategory
  status: NewsStatus
  publishAt?: string
  expireAt?: string
}
export interface NewsCreate {
  title: string
  body: string
  category: NewsCategory
}
export interface NewsPatch {
  title?: string
  body?: string
  status?: NewsStatus
  publishAt?: string | null
  expireAt?: string | null
}

export const categoryLabels: Record<NewsCategory, string> = { NEWS: '新闻资讯', PROMOTION: '优惠活动' }
export const newsStatusLabels: Record<NewsStatus, string> = {
  DRAFT: '草稿', PUBLISHED: '已发布', WITHDRAWN: '已撤下',
}

export const publicNews = (page = 1, size = 20) =>
  request<Page<News>>('/news?page=' + page + '&size=' + size)
export const publicNewsDetail = (id: string) =>
  request<News>('/news/' + encodeURIComponent(id))
export const adminNews = (page = 1, size = 10) =>
  request<Page<News>>('/admin/news?page=' + page + '&size=' + size)
export const createNews = (input: NewsCreate) =>
  request<News>('/admin/news', { method: 'POST', body: JSON.stringify(input) })
export const updateNews = (id: string, patch: NewsPatch) =>
  request<News>('/admin/news/' + encodeURIComponent(id), { method: 'PATCH', body: JSON.stringify(patch) })

export function newsError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试'
  const messages: Record<string, string> = {
    NEWS_NOT_FOUND: '资讯不存在，或尚未发布、已到期、已撤下。',
    INVALID_TITLE: '标题须为 1 至 120 个字符。',
    INVALID_BODY: '正文不能为空，且不能超过 60,000 字节。',
    PUBLISH_TIME_REQUIRED: '发布前必须填写发布时间。',
    INVALID_PUBLISH_WINDOW: '到期时间必须晚于发布时间；仅填到期时间时还需先填发布时间。',
    EMPTY_PATCH: '没有需要保存的修改。',
    INVALID_FILTER: '筛选参数不正确。',
  }
  return messages[error.code] || error.message
}

const shanghaiShift = 8 * 60 * 60 * 1000
/** 后端统一接收带偏移的 ISO 时刻；datetime-local 输入按北京时间解释。 */
export function toDateTimeInput(value?: string) {
  if (!value) return ''
  return new Date(Date.parse(value) + shanghaiShift).toISOString().slice(0, 16)
}
export function fromDateTimeInput(value: string) {
  return value ? new Date(value + ':00+08:00').toISOString() : null
}
const dateTimeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})
export function formatDateTime(value?: string) {
  return value ? dateTimeFormatter.format(new Date(value)).replaceAll('/', '-') : '不限期'
}
