<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import DriveIcon from './DriveIcon.vue'
import PaymentQr from './PaymentQr.vue'
import { createPaymentSession, ledger, pay, retry, type Ledger, type PaymentChannel, type PaymentKind, type PaymentSession } from '../api/payment'
import { ApiError } from '../api/client'
import { orderError } from '../api/order'

const props = defineProps<{ id: string, admin: boolean, status: string, orderVersion?: number }>()
const emit = defineEmits<{ updated: [] }>()

const data = ref<Ledger>()
const busy = ref(false)
const error = ref('')
const payKind = ref<PaymentKind>('INITIAL')
const channel = ref<PaymentChannel>('WECHAT')
const session = ref<PaymentSession>()
const clock = ref(Date.now())
let ticker: number | undefined

const channels: { value: PaymentChannel, label: string, short: string }[] = [
  { value: 'WECHAT', label: '微信支付', short: '微' },
  { value: 'ALIPAY', label: '支付宝', short: '支' },
  { value: 'UNIONPAY', label: '云闪付', short: '云' },
]
const kindLabel: Record<string, string> = {
  CASE_PAY: '租后赔偿补款', PAY: '首付租金', SUPPLEMENT: '补款', REFUND: '退款', FREEZE: '押金冻结', WAIVE: '免押', DEDUCT: '押金扣款（租后事项）',
  RELEASE: '押金解冻',
}
const channelLabel: Record<string, string> = { WECHAT: '微信支付', ALIPAY: '支付宝', UNIONPAY: '云闪付' }
const depositLabel: Record<string, string> = {
  PARTIALLY_DEDUCTED: '部分已扣', DEDUCTED: '已全部扣除', RELEASE_FAILED: '解押失败', NONE: '未冻结', FROZEN: '已冻结', RELEASED: '已解冻', WAIVED: '已免押',
  VEHICLE: '车辆押金', TRAFFIC: '违章押金',
}
const money = (amount: string) => '¥' + amount.replace(/\B(?=(\d{3})+\.)/g, ',')
const message = (e: unknown, fallback: string) => {
  if (e instanceof Error) return (e as Error & { reason?: string }).reason ?? e.message
  return fallback
}

const canInitial = computed(() => !!data.value && props.status === 'APPROVED'
  && data.value.depositStatus === 'NONE' && Number(data.value.netPaid) === 0)
const canBalance = computed(() => !!data.value && ['RENTING', 'RETURNED'].includes(props.status)
  && Number(data.value.due) > 0)
const canPayKind = computed(() => payKind.value === 'INITIAL' ? canInitial.value : canBalance.value)
const amountForKind = computed(() => !data.value ? '0.00' : payKind.value === 'INITIAL' ? data.value.payable : data.value.due)
const remaining = computed(() => {
  if (!session.value) return 0
  const end = Date.parse(session.value.expiresAt)
  if (Number.isNaN(end)) return 0
  return Math.max(0, Math.floor((end - clock.value) / 1000))
})
const expired = computed(() => !!session.value && (session.value.status !== 'PENDING' || remaining.value <= 0))
const countdown = computed(() => {
  const total = remaining.value
  return `${String(Math.floor(total / 60)).padStart(2, '0')}:${String(total % 60).padStart(2, '0')}`
})

function syncKind() {
  if (payKind.value === 'INITIAL' && !canInitial.value && canBalance.value) payKind.value = 'BALANCE'
  else if (payKind.value === 'BALANCE' && !canBalance.value && canInitial.value) payKind.value = 'INITIAL'
}
async function load() {
  try {
    data.value = await ledger(props.id, props.admin)
    syncKind()
  } catch { data.value = undefined }
}
watch(() => [canInitial.value, canBalance.value], syncKind, { immediate: true })
// 改选付款类型或渠道后，旧二维码在服务端保持待失效；本地先关闭旧码，点击生成会刷新并作废旧会话。
watch(() => [payKind.value, channel.value], () => { session.value = undefined })
watch(() => [props.id, props.status, props.orderVersion], () => {
  session.value = undefined
  error.value = ''
  void load()
}, { immediate: true })

async function submitDirect(kind: PaymentKind) {
  if (busy.value || !data.value) return
  busy.value = true; error.value = ''
  try {
    data.value = await pay(props.id, kind, data.value.orderVersion, data.value.billNo)
    session.value = undefined
    emit('updated')
  } catch (e) {
    error.value = orderError(e)
    if (e instanceof ApiError && ['ORDER_VERSION_CHANGED', 'BILL_CHANGED'].includes(e.code)) await load()
  } finally { busy.value = false }
}
async function requestQr() {
  if (busy.value || !data.value || !canPayKind.value) return
  if (Number(amountForKind.value) <= 0) {
    await submitDirect(payKind.value)
    return
  }
  busy.value = true; error.value = ''
  try {
    session.value = await createPaymentSession(props.id, {
      kind: payKind.value, channel: channel.value, orderVersion: data.value.orderVersion, billNo: data.value.billNo,
    })
    clock.value = Date.now()
  } catch (e) {
    error.value = orderError(e)
    if (e instanceof ApiError && ['ORDER_VERSION_CHANGED', 'BILL_CHANGED', 'ALREADY_PAID', 'NOTHING_DUE'].includes(e.code)) await load()
  } finally { busy.value = false }
}
async function confirmQr() {
  if (busy.value || !data.value || !session.value || expired.value) return
  busy.value = true; error.value = ''
  try {
    data.value = await pay(props.id, session.value.kind, data.value.orderVersion, data.value.billNo,
      session.value.id, session.value.channel)
    session.value = undefined
    emit('updated')
  } catch (e) {
    error.value = orderError(e)
    if (e instanceof ApiError) {
      if (['PAYMENT_QR_EXPIRED', 'PAYMENT_SESSION_INVALID'].includes(e.code)) session.value = undefined
      if (['ORDER_VERSION_CHANGED', 'BILL_CHANGED', 'PAYMENT_AMOUNT_CHANGED'].includes(e.code)) {
        session.value = undefined
        await load()
      }
    }
  } finally { busy.value = false }
}
async function again(entryId: number) {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    data.value = await retry(props.id, entryId)
    emit('updated')
  } catch (e) {
    error.value = message(e, '重试未成功')
  } finally { busy.value = false }
}
onMounted(() => { ticker = window.setInterval(() => { clock.value = Date.now() }, 1000) })
onBeforeUnmount(() => window.clearInterval(ticker))
defineExpose({ canInitial, canBalance, data })
</script>

<template>
  <section v-if="data" class="panel payment-desk">
    <h3><DriveIcon name="wallet" />收银台</h3>
    <div class="charge"><span>最终应付</span><b>{{ money(data.payable) }}</b></div>
    <div class="charge"><span>净已付</span><b>{{ money(data.netPaid) }}</b></div>
    <div v-if="Number(data.due) > 0" class="charge"><span>待补款</span><b class="saving">{{ money(data.due) }}</b></div>
    <div v-if="Number(data.refundable) > 0" class="charge"><span>待退款</span><b>{{ money(data.refundable) }}</b></div>
    <div class="charge">
      <span>押金<small>租金与押金分开记账，冻结与解冻均不计营收</small></span>
      <b>{{ money(data.depositAmount) }} · {{ depositLabel[data.depositStatus] ?? data.depositStatus }}</b>
    </div>
    <div v-for="deposit in data.deposits" :key="deposit.type" class="charge deposit-line">
      <span>{{ depositLabel[deposit.type] ?? deposit.type }}</span>
      <b>{{ money(deposit.amount) }} · {{ depositLabel[deposit.status] ?? deposit.status }}</b>
    </div>

    <div v-if="!admin && (canInitial || canBalance)" class="pay-box">
      <div class="pay-step">
        <span class="step-label">付款类型</span>
        <div class="kind-row">
          <button type="button" class="pay-kind" :class="{ on: payKind === 'INITIAL' }" :disabled="busy || !canInitial"
            @click="payKind = 'INITIAL'">
            <b>首付</b><small>{{ canInitial ? money(data.payable) : '当前不可支付' }}</small>
          </button>
          <button type="button" class="pay-kind" :class="{ on: payKind === 'BALANCE' }" :disabled="busy || !canBalance"
            @click="payKind = 'BALANCE'">
            <b>补款</b><small>{{ canBalance ? money(data.due) : '当前无补款' }}</small>
          </button>
        </div>
      </div>
      <div class="pay-step">
        <span class="step-label">付款渠道</span>
        <div class="channel-row">
          <button v-for="c in channels" :key="c.value" type="button" class="pay-channel" :class="[c.value.toLowerCase(), { on: channel === c.value }]"
            :disabled="busy" @click="channel = c.value">
            <span class="channel-mark">{{ c.short }}</span><span>{{ c.label }}</span>
          </button>
        </div>
      </div>
      <button v-if="!session" type="button" class="go pay-generate" :disabled="busy || !canPayKind" @click="requestQr">
        {{ busy ? '正在生成…' : Number(amountForKind) > 0 ? '生成模拟付款二维码' : '确认0元订单并冻结押金' }}
      </button>
      <div v-if="session" class="qr-panel">
        <div class="split qr-top">
          <b>{{ channelLabel[session.channel] ?? session.channel }} · {{ session.kind === 'INITIAL' ? '首付' : '补款' }}</b>
          <span class="qr-pill">十分钟有效</span>
        </div>
        <PaymentQr :payload="session.qrPayload" :channel="session.channel" />
        <div class="qr-amount">{{ money(session.amount) }}</div>
        <p class="sub">请使用{{ channelLabel[session.channel] ?? session.channel }}扫码（模拟二维码，不会真实扣款）。</p>
        <p v-if="expired" class="error" role="alert">二维码已过期，请刷新二维码后重新扫码。</p>
        <p v-else class="sub qr-count">剩余有效时间 <b>{{ countdown }}</b></p>
        <div class="qr-actions">
          <button type="button" class="soft" :disabled="busy" @click="requestQr">刷新二维码</button>
          <button type="button" class="go" :disabled="busy || expired" @click="confirmQr">模拟扫码支付成功</button>
        </div>
      </div>
    </div>
    <p v-else-if="!admin" class="sub desk-note">当前没有待支付的款项。</p>
    <p v-else class="sub desk-note">管理员可查看资金流水并重试失败流水；付款由订单本人在用户端操作。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <p v-for="failed in data.entries.filter(e => e.status === 'FAILED' && ['REFUND', 'RELEASE'].includes(e.kind))"
      :key="failed.id" class="error" role="status">
      {{ kindLabel[failed.kind] }} {{ money(failed.amount) }} 尚未完成，{{ admin ? '请在下方重试' : '等待门店处理' }}
    </p>
    <details v-if="data.entries.length" open>
      <summary>资金流水 · {{ data.entries.length }} 笔 <DriveIcon name="down" /></summary>
      <div v-for="entry in data.entries" :key="entry.id" class="split entry">
        <span>
          {{ kindLabel[entry.kind] ?? entry.kind }} {{ money(entry.amount) }}
          <small>{{ entry.status === 'SUCCESS' ? '成功' : '失败' }}</small>
          <small v-if="entry.channel">{{ channelLabel[entry.channel] ?? entry.channel }}</small>
          <small v-if="entry.failureReason">{{ entry.failureReason }}</small>
        </span>
        <button v-if="admin && entry.status === 'FAILED' && ['REFUND','RELEASE'].includes(entry.kind)"
          :disabled="busy" @click="again(entry.id)">重试</button>
      </div>
    </details>
  </section>
</template>

<style scoped>
.pay-box { display: grid; gap: 12px; margin: 14px 0; padding-top: 12px; border-top: 1px dashed var(--line, #e5e7eb); }
.pay-step { display: grid; gap: 6px; }
.step-label { font-size: 13px; font-weight: 700; color: var(--muted, #78716c); }
.kind-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.pay-kind { display: flex; flex-direction: column; align-items: flex-start; gap: 2px; padding: 10px 12px; text-align: left;
  border: 1px solid var(--line, #d6d3d1); border-radius: 10px; background: #fff; color: inherit; cursor: pointer; }
.pay-kind b { font-size: 15px; }
.pay-kind small { color: var(--muted, #78716c); }
.pay-kind.on, .pay-channel.on { border-color: #075ed5; background: var(--soft, #eff6ff); box-shadow: 0 0 0 1px #075ed5; }
.pay-kind:disabled, .pay-channel:disabled { opacity: .55; cursor: not-allowed; }
.channel-row { display: flex; flex-wrap: wrap; gap: 8px; }
.pay-channel { display: inline-flex; align-items: center; gap: 6px; padding: 7px 11px; border: 1px solid var(--line, #d6d3d1);
  border-radius: 999px; background: #fff; color: inherit; cursor: pointer; font-weight: 600; }
.channel-mark { display: inline-grid; place-items: center; width: 23px; height: 23px; border-radius: 7px; color: #fff; font-size: 13px; }
.pay-channel.wechat .channel-mark { background: #16a34a; }
.pay-channel.alipay .channel-mark { background: #2563eb; }
.pay-channel.unionpay .channel-mark { background: #c23b3b; }
.pay-generate { width: 100%; }
.qr-panel { display: grid; gap: 8px; justify-items: center; width: 100%; padding: 14px; box-sizing: border-box;
  border: 1px solid var(--line, #e5e7eb); border-radius: 12px; background: var(--soft, #f8fafc); }
.qr-top { width: 100%; text-align: left; align-items: center; }
.qr-pill { padding: 3px 10px; border-radius: 14px; background: #eaf3ff; color: #1659ba; font-size: 12px; font-weight: 600; }
.qr-amount { font-size: 26px; font-weight: 800; line-height: 1.2; }
.qr-count b { color: #075ed5; font-variant-numeric: tabular-nums; }
.qr-actions { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; width: 100%; }
.qr-actions button { flex: 1; min-width: 150px; }
.error { color: #c0392b; }
.desk-note { margin: 10px 0 4px; }
.entry small { margin-left: 6px; color: var(--muted, #78716c); }
</style>
