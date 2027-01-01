import { request } from './client'

export interface Entry {
  id: number
  businessKey: string
  kind: string
  amount: string
  status: string
  sourceEntryId?: number | null
  billNo?: string | null
  failureReason?: string | null
  createdAt: string
  succeededAt?: string | null
  channel?: string | null
}

export type PaymentChannel = 'WECHAT' | 'ALIPAY' | 'UNIONPAY'
export type PaymentKind = 'INITIAL' | 'BALANCE' | 'CASE'

export interface PaymentSession {
  id: number
  orderId: number
  kind: PaymentKind
  channel: PaymentChannel
  amount: string
  status: string
  qrToken: string
  qrPayload: string
  orderVersion?: number | null
  billNo?: string | null
  createdAt: string
  expiresAt: string
  remainingSeconds: number
}

export interface Deposit {
  type: string
  amount: string
  status: string
}

export interface Ledger {
  orderId: string
  orderNo: string
  status: string
  orderVersion: number
  billNo?: string | null
  payable: string
  netPaid: string
  due: string
  refundable: string
  depositStatus: string
  depositAmount: string
  deposits: Deposit[]
  entries: Entry[]
  asOf: string
}

export function ledger(orderId: string, admin: boolean) {
  return request<Ledger>((admin ? '/admin' : '') + '/orders/' + orderId + '/ledger')
}

export function pay(orderId: string, kind: PaymentKind, orderVersion?: number | null, billNo?: string | null,
                    paymentSessionId?: number, channel?: PaymentChannel, caseId?: number) {
  return request<Ledger>('/orders/' + orderId + '/payments', {
    method: 'POST',
    body: JSON.stringify({ kind, orderVersion, billNo, paymentSessionId, channel, caseId }),
  })
}

export function createPaymentSession(orderId: string, input: {
  kind: PaymentKind, channel: PaymentChannel, orderVersion?: number | null, billNo?: string | null, caseId?: number,
}) {
  return request<PaymentSession>('/orders/' + orderId + '/payment-sessions', {
    method: 'POST', body: JSON.stringify(input),
  })
}

export function retry(orderId: string, entryId: number) {
  return request<Ledger>('/admin/orders/' + orderId + '/ledger/' + entryId + '/retry', {
    method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
  })
}
