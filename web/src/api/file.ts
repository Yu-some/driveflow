import { ApiError, request, sessionToken } from './client'

export type FileScope = 'VEHICLE' | 'HANDOVER' | 'SERVICE_REQUEST'
export interface UploadedFile { id: string }

export async function uploadImage(file: File, scope: FileScope) {
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', file)
  return request<UploadedFile>('/files', { method: 'POST', body: form })
}

/** 普通用户上传自己的自助交接凭证或服务工单照片（私有，按订单授权回读）。 */
export async function uploadUserImage(file: File, scope: 'HANDOVER' | 'SERVICE_REQUEST') {
  const form = new FormData()
  form.append('scope', scope)
  form.append('file', file)
  return request<UploadedFile>('/me/files', { method: 'POST', body: form })
}

export function publicFileUrl(id: string) {
  return '/api/v1/files/' + encodeURIComponent(id)
}

/** 私有交接凭证不能用裸 img 请求，先用内存令牌取回 Blob 再预览。 */
export async function loadAuthorizedPreview(id: string) {
  const response = await fetch(publicFileUrl(id), {
    headers: { Authorization: 'Bearer ' + sessionToken() },
    signal: AbortSignal.timeout(12000),
  })
  if (!response.ok) throw new Error('无法读取已上传文件')
  return URL.createObjectURL(await response.blob())
}

export function uploadError(error: unknown) {
  if (!(error instanceof ApiError)) return '上传失败，请检查网络后重试。'
  const messages: Record<string, string> = {
    EMPTY_FILE: '请选择不为空的图片文件。',
    INVALID_FILE_TYPE: '仅支持真实的 PNG 或 JPEG 图片，修改后缀名的文件会被拒绝。',
    FILE_TOO_LARGE: '图片不能超过 5 MiB。',
    INVALID_SCOPE: '文件用途不正确，请重新选择。',
    UNAUTHORIZED: '登录已过期，请重新登录后再上传。',
    FORBIDDEN: '当前账号不能上传这类图片。',
  }
  return messages[error.code] || error.message
}
