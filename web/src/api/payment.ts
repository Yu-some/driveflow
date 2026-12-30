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

export function pay(orderId: string, kind: 'INITIAL' | 'BALANCE', orderVersion: number, billNo?: string | null) {
  return request<Ledger>('/orders/' + orderId + '/payments', {
    method: 'POST',
    body: JSON.stringify({ kind, orderVersion, billNo }),
  })
}

export function retry(orderId: string, entryId: number) {
  return request<Ledger>('/admin/orders/' + orderId + '/ledger/' + entryId + '/retry', {
    method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
  })
}
