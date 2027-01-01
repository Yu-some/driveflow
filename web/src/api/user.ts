import { ApiError, request } from './client'
import type { Page } from './order'
import type { User } from './session'

export interface RegisterInput {
  username: string
  password: string
  nickname: string
}
export interface ProfilePatch {
  nickname?: string
  phone?: string
}
export interface AdminUserPatch extends ProfilePatch {
  status?: 'ACTIVE' | 'DISABLED'
}
export interface UserFilters {
  username?: string
  status?: '' | 'ACTIVE' | 'DISABLED'
  page?: number
  size?: number
}

export const registerAccount = (input: RegisterInput) =>
  request<User>('/auth/register', { method: 'POST', body: JSON.stringify(input) })

export const updateProfile = (patch: ProfilePatch) =>
  request<User>('/me', { method: 'PATCH', body: JSON.stringify(patch) })

export function listUsers(filters: UserFilters = {}) {
  const params = new URLSearchParams()
  if (filters.username?.trim()) params.set('username', filters.username.trim())
  if (filters.status) params.set('status', filters.status)
  params.set('page', String(filters.page ?? 1))
  params.set('size', String(filters.size ?? 10))
  return request<Page<User>>('/admin/users?' + params)
}

export const updateUser = (id: string, patch: AdminUserPatch) =>
  request<User>('/admin/users/' + encodeURIComponent(id), { method: 'PATCH', body: JSON.stringify(patch) })

export function userError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试'
  const messages: Record<string, string> = {
    USERNAME_TAKEN: '该手机号已注册，请直接登录。',
    INVALID_USERNAME: '请输入手机号。',
    INVALID_ACCOUNT_PHONE: '请输入正确的 11 位手机号。',
    INVALID_NICKNAME: '昵称须为 1 至 40 个字符。',
    INVALID_PASSWORD: '密码须为 1 至 72 字节。',
    INVALID_PHONE: '联系电话不能超过 24 个字符。',
    INVALID_STATUS: '账号状态不合法，请重新选择。',
    EMPTY_PATCH: '没有需要保存的修改。',
    USER_NOT_FOUND: '账号不存在，请刷新列表。',
    LOGIN_FAILED: '账号或密码错误，或账号已停用。',
  }
  return messages[error.code] || error.message
}

export function maskPhone(phone?: string) {
  if (!phone) return '未填写'
  if (phone.length <= 4) return '****'
  return '*'.repeat(phone.length - 4) + phone.slice(-4)
}
