interface Envelope<T> {
  code: string
  message: string
  data: T
  requestId: string
}

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string, public requestId?: string,
    public data?: unknown) {
    super(message)
  }
}

let token = ''
let onExpired = () => {}

export function setSession(accessToken: string, expired: () => void) {
  token = accessToken
  onExpired = expired
}

/** 仅用于建立需要自行携带令牌的 WebSocket 首帧认证；令牌不进入 URL。 */
export function sessionToken() {
  return token
}

export async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  if (typeof init.body === 'string') headers.set('Content-Type', 'application/json')
  const sentToken = token
  if (sentToken) headers.set('Authorization', 'Bearer ' + sentToken)
  let response: Response
  let result: Envelope<T>
  try {
    response = await fetch('/api/v1' + path, {
      ...init, headers, signal: init.signal ?? AbortSignal.timeout(12000),
    })
    result = await response.json()
  } catch {
    throw new ApiError(0, 'NETWORK', '暂时无法连接服务，请检查网络后重试')
  }
  if (response.status === 401 && sentToken && sentToken === token) onExpired()
  if (!response.ok || result.code !== 'OK') {
    throw new ApiError(response.status, result.code, result.message || '请求失败', result.requestId, result.data)
  }
  return result.data
}
