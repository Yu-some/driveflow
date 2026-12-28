import { request } from './client'

export interface User {
  id: string
  username: string
  nickname: string
  phone?: string
  role: 'USER' | 'ADMIN'
  storeId?: number
  status: string
}

interface Session { user: User; accessToken: string; expiresAt: string }

export const login = (username: string, password: string) =>
  request<Session>('/auth/login', { method: 'POST', body: JSON.stringify({ username, password }) })
export const logout = () => request('/auth/logout', { method: 'POST' })
export const me = () => request<User>('/me')
export const health = (admin = false) => request<{ status: string }>(admin ? '/admin/health' : '/health')
