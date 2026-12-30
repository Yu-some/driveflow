<script setup lang="ts">
import { ref, watch } from 'vue'
import DriveIcon from './DriveIcon.vue'
import { ledger, pay, retry, type Ledger } from '../api/payment'
import { ApiError } from '../api/client'
import { orderError } from '../api/order'

const props = defineProps<{ id: string, admin: boolean, status: string, orderVersion?: number }>()
const emit = defineEmits<{ updated: [] }>()

const data = ref<Ledger>()
const busy = ref(false)
const error = ref('')

const kindLabel: Record<string, string> = {
  CASE_PAY: '租后赔偿补款', PAY: '首付租金', SUPPLEMENT: '补款', REFUND: '退款', FREEZE: '押金冻结', WAIVE: '免押', DEDUCT: '押金扣款（租后事项）',
  RELEASE: '押金解冻',
}
const depositLabel: Record<string, string> = {
  PARTIALLY_DEDUCTED: '部分已扣', DEDUCTED: '已全部扣除', RELEASE_FAILED: '解押失败', NONE: '未冻结', FROZEN: '已冻结', RELEASED: '已解冻', WAIVED: '已免押',
  VEHICLE: '车辆押金', TRAFFIC: '违章押金',
}
const money = (amount: string) => '¥' + amount.replace(/\B(?=(\d{3})+\.)/g, ',')
const payableNow = () => ['APPROVED', 'RENTING', 'RETURNED'].includes(props.status)
const message = (e: unknown, fallback: string) => {
  if (e instanceof Error) return (e as Error & { reason?: string }).reason ?? e.message
  return fallback
}

async function load() {
  try { data.value = await ledger(props.id, props.admin) } catch { data.value = undefined }
}

async function submit(kind: 'INITIAL' | 'BALANCE') {
  if (busy.value || !data.value) return
  busy.value = true
  error.value = ''
  try {
    data.value = await pay(props.id, kind, data.value.orderVersion, data.value.billNo)
    emit('updated')
  } catch (e) {
    error.value = orderError(e)
    if (e instanceof ApiError && ['ORDER_VERSION_CHANGED', 'BILL_CHANGED'].includes(e.code)) await load()
  } finally { busy.value = false }
}

async function again(entryId: number) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    data.value = await retry(props.id, entryId)
    emit('updated')
  } catch (e) {
    error.value = message(e, '重试未成功')
  } finally { busy.value = false }
}

watch(() => [props.id, props.status, props.orderVersion], load, { immediate: true })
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

    <div v-if="!admin" class="desk-actions">
      <button v-if="status === 'APPROVED' && data.depositStatus === 'NONE' && Number(data.netPaid) === 0"
        :disabled="busy" @click="submit('INITIAL')">确认付款并冻结押金</button>
      <button v-if="payableNow() && Number(data.due) > 0 && status !== 'APPROVED'"
        :disabled="busy" @click="submit('BALANCE')">补款 {{ money(data.due) }}</button>
    </div>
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
          <small v-if="entry.failureReason">{{ entry.failureReason }}</small>
        </span>
        <button v-if="admin && entry.status === 'FAILED' && ['REFUND','RELEASE'].includes(entry.kind)"
          :disabled="busy" @click="again(entry.id)">重试</button>
      </div>
    </details>
  </section>
</template>

<style scoped>
.desk-actions { display: flex; gap: 8px; margin: 12px 0; }
.desk-actions button { flex: 1; }
.entry small { margin-left: 6px; color: var(--muted, #78716c); }
</style>
