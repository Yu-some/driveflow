import { request, sessionToken } from './client'
import type { Page } from './order'

export interface Message {
  id: string
  orderId: string
  content: string
  createdAt: string
  readAt?: string
}
export interface InboxConnection {
  close(): void
}
type InboxSignal = 'READY' | 'INBOX_CHANGED' | 'PONG' | 'AUTH_FAILED' | 'AUTH_REQUIRED'

export const listMessages = (unread = false, page = 1, size = 20) =>
  request<Page<Message>>('/messages?unread=' + unread + '&page=' + page + '&size=' + size)
export const markMessageRead = (id: string) =>
  request<Message>('/messages/' + encodeURIComponent(id), { method: 'PATCH', body: JSON.stringify({ read: true }) })

/**
 * 首帧发送内存中的访问令牌，不在 URL 放凭据；收到 READY 或 INBOX_CHANGED 即刷新列表。
 * 断线自动退避重连，页面原有 5 秒轮询会继续作为推送不可用时的兜底。
 */
export const inboxChanged = 'driveflow:inbox-changed'

export function connectInbox(onReady: () => void, onChanged: () => void): InboxConnection {
  let socket: WebSocket | undefined
  let timer: number | undefined
  let retries = 0
  let closed = false

  function schedule() {
    if (closed) return
    const delay = Math.min(30000, 1000 * 2 ** Math.min(retries++, 5))
    timer = window.setTimeout(open, delay)
  }
  function open() {
    const token = sessionToken()
    if (closed || !token) return
    const scheme = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    const current = new WebSocket(scheme + '//' + window.location.host + '/api/v1/messages/stream')
    socket = current
    current.onopen = () => current.send(JSON.stringify({ type: 'AUTH', token }))
    current.onmessage = event => {
      if (current !== socket || typeof event.data !== 'string') return
      try {
        const signal = (JSON.parse(event.data) as { type?: InboxSignal }).type
        if (signal === 'READY') {
          retries = 0
          onReady()
        } else if (signal === 'INBOX_CHANGED') onChanged()
        else if (signal === 'AUTH_FAILED' || signal === 'AUTH_REQUIRED') current.close()
      } catch {
        current.close()
      }
    }
    current.onclose = () => {
      if (socket === current) socket = undefined
      schedule()
    }
    current.onerror = () => current.close()
  }

  open()
  return {
    close() {
      closed = true
      if (timer !== undefined) window.clearTimeout(timer)
      socket?.close()
      socket = undefined
    },
  }
}
