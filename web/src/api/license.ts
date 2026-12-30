import { ApiError, request } from './client'

export type LicenseStatus = 'MISSING' | 'PENDING_REVIEW' | 'VERIFIED' | 'REJECTED' | 'EXPIRED'
export interface LicenseSubmission {
  id: number
  status: string
  verifiedName: string
  idNumberMasked: string
  licenseNoMasked: string
  licenseClass: string
  validFrom: string
  validUntil: string
  frontFileId?: number
  backFileId?: number
  rejectReason?: string
  createdAt: string
}
export interface DriverLicense {
  status: LicenseStatus
  eligibleNow: boolean
  depositFreeEligible: boolean
  license?: {
    verifiedName: string
    idNumberMasked: string
    licenseNoMasked: string
    licenseClass: string
    validFrom: string
    validUntil: string
    depositFreeEligible: boolean
  }
  latestSubmission?: LicenseSubmission
}
export interface UserLicenseBrief {
  userId: number
  status: string
  eligibleNow: boolean
  depositFreeEligible: boolean
  validUntil: string | null
}
export interface LicenseInput {
  verifiedName: string
  idNumber: string
  licenseNo: string
  licenseClass: string
  validFrom: string
  validUntil: string
  frontFileId: string
  backFileId: string
}

export function getDriverLicense() {
  return request<DriverLicense>('/me/driver-license')
}

export async function uploadLicenseDocument(file: File) {
  const form = new FormData()
  form.append('file', file)
  return request<{ id: string }>('/me/driver-license/files', { method: 'POST', body: form })
}

export function submitDriverLicense(input: LicenseInput) {
  return request<LicenseSubmission>('/me/driver-license/submissions', { method: 'POST', body: JSON.stringify(input) })
}

export function listLicenseSubmissions(status: string, page = 1, size = 20) {
  return request<{ items: LicenseSubmission[]; page: number; size: number; total: number }>(
    `/admin/driver-license-submissions?status=${encodeURIComponent(status)}&page=${page}&size=${size}`)
}

export function reviewLicense(id: number, approve: boolean, reason: string, depositFreeEligible: boolean) {
  return request<LicenseSubmission>(`/admin/driver-license-submissions/${id}/decision`, {
    method: 'POST', body: JSON.stringify({ approve, reason, depositFreeEligible }),
  })
}

export function listUserLicenseStatuses(userIds: string[]) {
  return request<UserLicenseBrief[]>('/admin/driver-license-statuses?userIds=' + encodeURIComponent(userIds.join(',')))
}

export function licenseError(error: unknown) {
  if (!(error instanceof ApiError)) return '操作失败，请稍后重试。'
  const messages: Record<string, string> = {
    LICENSE_EXPIRED: '驾驶证已过期，请检查有效期后重新提交。',
    LICENSE_NOT_YET_VALID: '驾驶证尚未生效，生效日期需不晚于取车日。',
    LICENSE_ALREADY_BOUND: '该驾驶证已绑定其他账号。',
    INVALID_LICENSE_CLASS: '当前仅支持 C1、C2 小型汽车驾驶证。',
    LICENSE_CLASS_MISMATCH: '准驾车型不符：手动挡车辆仅支持 C1，自动挡车辆支持 C1/C2。',
    INVALID_LICENSE_PERIOD: '驾驶证有效期起止不正确。',
    INVALID_LICENSE_NUMBER: '证件号码应为 6～32 位字母、数字或连字符。',
    INVALID_LICENSE_FILE: '请重新上传本人清晰的有效证件图片。',
    LICENSE_USER_ONLY: '只有普通租车用户可以提交驾驶资格。',
    FORBIDDEN: '只有总部审核人员可以查看或审核驾驶资格。',
    INVALID_REASON: '拒绝时必须填写原因。',
  }
  return messages[error.code] || error.message
}
