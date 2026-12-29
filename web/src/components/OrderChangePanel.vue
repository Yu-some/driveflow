<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { request } from '../api/client'
import { orderError, type Order, type Quote } from '../api/order'
import { useStores } from '../api/stores'

interface Change {
  id: number, orderId: number, kind: 'MODIFY'|'EXTEND'|'SWAP', status: string, orderVersion: number,
  newStartAt?: string | null, newEndAt?: string | null, newReturnStoreId?: number | null,
  newVehicleId?: number | null, delta: string, releaseAppointments: number[], releaseConfirmed: boolean,
  reason?: string | null, createdAt?: string, decidedAt?: string | null, newQuote?: Quote,
}
interface Appt { id: number, storeId: number, appointmentDate: string, startHour: number, status: string }
interface QuoteView {
  kind: string, orderVersion: number, originalPayable: string, proposedPayable: string, delta: string,
  originalQuote: Quote, proposedQuote: Quote, affectedAppointments: Appt[], releaseRequired: boolean,
}
const props = defineProps<{ order: Order, admin: boolean, branch?: number }>()
const emit = defineEmits<{ changed: [] }>()
const { stores, name } = useStores()
const list = ref<Change[]>([])
const busy = ref(false)
const error = ref('')
const timed = computed(() => !!(props.order.startAt && props.order.endAt))
const pending = computed(() => list.value.find(c => c.status === 'PENDING'))
const kindLabels: Record<string, string> = { MODIFY: '改单', EXTEND: '续租', SWAP: '换车' }
const statusLabels: Record<string, string> = { PENDING: '待处理', APPROVED: '已生效', REJECTED: '已拒绝', CANCELLED: '已失效', EXPIRED: '已过期' }
const canModify = computed(() => !props.admin && timed.value && props.order.status === 'APPROVED'
  && !pending.value && !!props.order.startAt && new Date(props.order.startAt).getTime() > Date.now())
const canExtend = computed(() => !props.admin && timed.value && props.order.status === 'RENTING'
  && !pending.value && !!props.order.endAt && new Date(props.order.endAt).getTime() > Date.now())
const canDecide = computed(() => props.admin && !!pending.value && ['MODIFY', 'EXTEND'].includes(pending.value.kind)
  && (!props.branch || props.branch === props.order.pickupStoreId))
const canConfirm = computed(() => !props.admin && pending.value?.kind === 'SWAP')
const canPropose = computed(() => props.admin && timed.value && ['APPROVED', 'RENTING'].includes(props.order.status)
  && !pending.value && (!props.branch || props.branch === props.order.pickupStoreId))

const kind = ref<'MODIFY'|'EXTEND'>('MODIFY')
const newStart = ref('')
const newEnd = ref('')
const returnStoreId = ref<number>()
const preview = ref<QuoteView>()
const releaseConfirm = ref(false)
const reason = ref('')
const swapVehicleId = ref('')
const actionError = ref('')

const money = (v: string) => '¥' + Number(v).toFixed(2)
const local = (v?: string | null) => v ? v.slice(0, 16) : ''
const offset = (v: string) => v.length === 16 ? v + ':00+08:00' : v
const deltaText = computed(() => {
  if (!preview.value) return ''
  const d = Number(preview.value.delta)
  return d > 0 ? `需补 ${money(preview.value.delta)}` : d < 0 ? `应退 ${money(String(Math.abs(d)))}` : '无差额'
})

async function load() {
  try {
    list.value = await request<Change[]>((props.admin ? '/admin' : '') + `/orders/${props.order.id}/changes`)
  } catch (e) { error.value = orderError(e) }
}
function resetForm() {
  kind.value = props.order.status === 'APPROVED' ? 'MODIFY' : 'EXTEND'
  newStart.value = local(props.order.startAt)
  newEnd.value = local(props.order.endAt)
  returnStoreId.value = props.order.returnStoreId
  preview.value = undefined
  releaseConfirm.value = false
  reason.value = ''
  swapVehicleId.value = ''
  actionError.value = ''
}
watch(() => [props.order.id, props.order.orderVersion, props.order.status, props.order.startAt, props.order.endAt], () => {
  resetForm()
  void load()
}, { immediate: true })

function target(k: 'MODIFY'|'EXTEND') {
  return k === 'EXTEND'
    ? { endAt: offset(newEnd.value) }
    : { startAt: offset(newStart.value), endAt: offset(newEnd.value), returnStoreId: returnStoreId.value }
}
async function trial() {
  if (busy.value) return
  busy.value = true
  actionError.value = ''
  preview.value = undefined
  try {
    preview.value = await request<QuoteView>(`/orders/${props.order.id}/change-quotes`, {
      method: 'POST', body: JSON.stringify({ kind: kind.value, target: target(kind.value) }),
    })
    releaseConfirm.value = false
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
async function submit() {
  if (!preview.value || busy.value) return
  busy.value = true
  actionError.value = ''
  try {
    await request(`/orders/${props.order.id}/changes`, {
      method: 'POST',
      headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({
        kind: kind.value, target: target(kind.value), orderVersion: preview.value.orderVersion,
        quoteFingerprint: preview.value.proposedQuote.quoteFingerprint, releaseConfirm: releaseConfirm.value,
      }),
    })
    emit('changed')
    await load()
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
async function decide(decision: 'APPROVE'|'REJECT') {
  if (!pending.value || busy.value) return
  busy.value = true
  actionError.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/changes/${pending.value.id}/decision`, {
      method: 'POST',
      headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ decision, reason: reason.value }),
    })
    emit('changed')
    await load()
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
async function confirmSwap() {
  if (!pending.value || busy.value) return
  busy.value = true
  actionError.value = ''
  try {
    await request(`/orders/${props.order.id}/changes/${pending.value.id}/confirm`, {
      method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
    })
    emit('changed')
    await load()
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
async function proposeSwap() {
  if (busy.value) return
  busy.value = true
  actionError.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/changes`, {
      method: 'POST',
      headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ vehicleId: Number(swapVehicleId.value), reason: reason.value }),
    })
    emit('changed')
    await load()
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <div v-if="timed" class="change-panel">
    <h4>行程变更</h4>
    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <div v-if="pending" class="pending">
      <p>
        <strong>{{ kindLabels[pending.kind] }}申请 · {{ statusLabels[pending.status] }}</strong>
        <span v-if="pending.kind === 'MODIFY'">新行程 {{ pending.newStartAt?.slice(5,16).replace('T',' ') }} → {{ pending.newEndAt?.slice(5,16).replace('T',' ') }}</span>
        <span v-else-if="pending.kind === 'EXTEND'">续至 {{ pending.newEndAt?.slice(5,16).replace('T',' ') }}</span>
        <span v-else>替代车辆编号 {{ pending.newVehicleId }}</span>
        <span>　差价 {{ money(pending.delta) }}（{{ Number(pending.delta) >= 0 ? '补款' : '退款' }}）</span>
      </p>
      <p v-if="pending.reason" class="sub">说明：{{ pending.reason }}</p>

      <template v-if="canConfirm">
        <button type="button" class="go" :disabled="busy" @click="confirmSwap">确认接受替代车辆</button>
        <p class="sub">确认后原车转入维保，订单车辆与报价按新方案更新。</p>
      </template>
      <template v-if="canDecide">
        <label>审核意见（拒绝时必填）
          <textarea v-model="reason" rows="2" maxlength="300" :disabled="busy" />
        </label>
        <div class="acts">
          <button type="button" class="danger" :disabled="busy" @click="decide('REJECT')">拒绝</button>
          <button type="button" class="go" :disabled="busy" @click="decide('APPROVE')">通过并生效</button>
        </div>
        <p class="sub">通过时会重新校验库存、报价、订单版本与时限；失败保留原单。</p>
      </template>
    </div>

    <p v-if="actionError" class="error" role="alert">{{ actionError }}</p>

    <form v-if="canModify" class="trial" @submit.prevent="trial">
      <strong>取车前改单</strong>
      <div class="cols">
        <label>新取车时刻（北京时间）<input v-model="newStart" type="datetime-local" step="1800" :disabled="busy" required></label>
        <label>新归还时刻（北京时间）<input v-model="newEnd" type="datetime-local" step="1800" :disabled="busy" required></label>
      </div>
      <label>还车门店
        <select v-model.number="returnStoreId" :disabled="busy">
          <option v-for="s in stores" :key="s.id" :value="s.id">{{ s.name }}（{{ s.openHour }}:00–{{ s.closeHour }}:00）</option>
        </select>
      </label>
      <button class="soft" :disabled="busy">试算新行程</button>
    </form>

    <form v-if="canExtend" class="trial" @submit.prevent="trial">
      <strong>在租续租</strong>
      <label>新的约定归还时刻（北京时间）<input v-model="newEnd" type="datetime-local" step="1800" :disabled="busy" required></label>
      <button class="soft" :disabled="busy">试算续租费用</button>
      <p class="sub">续租只对新增时段按原计价版本与保障方案计费，不重复收取整备费与异地费。</p>
    </form>

    <div v-if="preview" class="preview">
      <p class="split"><span>原价</span><strong>{{ money(preview.originalPayable) }}</strong></p>
      <p class="split"><span>新价</span><strong>{{ money(preview.proposedPayable) }}</strong></p>
      <p class="split"><span>差额</span><strong>{{ deltaText }}</strong></p>
      <ul v-if="preview.affectedAppointments.length" class="appts">
        <li v-for="a in preview.affectedAppointments" :key="a.id">
          将释放还车预约：{{ a.appointmentDate }} {{ String(a.startHour).padStart(2, '0') }}:00 到 {{ name(a.storeId) }}
        </li>
      </ul>
      <label v-if="preview.releaseRequired" class="confirm">
        <input v-model="releaseConfirm" type="checkbox" :disabled="busy">
        我同意释放以上还车预约，并在续租生效后重新预约还车
      </label>
      <button type="button" class="go" :disabled="busy || (preview.releaseRequired && !releaseConfirm)" @click="submit">
        提交{{ kind === 'MODIFY' ? '改单' : '续租' }}申请
      </button>
    </div>

    <form v-if="canPropose && !canConfirm" class="trial" @submit.prevent="proposeSwap">
      <strong>故障换车（门店提议，用户确认）</strong>
      <div class="cols">
        <label>替代车辆编号<input v-model="swapVehicleId" inputmode="numeric" placeholder="同店同级或升级车辆" :disabled="busy" required></label>
        <label>换车原因<input v-model="reason" maxlength="300" placeholder="如：原车故障" :disabled="busy" required></label>
      </div>
      <button class="soft" :disabled="busy">向用户提出换车方案</button>
      <p class="sub">替代车辆需在本店上架、可租且日租价不低于原车；用户确认后生效。</p>
    </form>

    <details v-if="list.length" class="history">
      <summary>变更记录（{{ list.length }}）</summary>
      <p v-for="c in list" :key="c.id" class="sub">
        #{{ c.id }} {{ kindLabels[c.kind] }} · {{ statusLabels[c.status] }} · 差价 {{ money(c.delta) }}
        <template v-if="c.newEndAt"> · 新归还 {{ c.newEndAt.slice(5,16).replace('T',' ') }}</template>
        <template v-if="c.newVehicleId"> · 替代车辆 {{ c.newVehicleId }}</template>
        <template v-if="c.reason"> · {{ c.reason }}</template>
      </p>
    </details>
  </div>
</template>

<style scoped>
.change-panel { margin-top: 16px; border-top: 1px dashed var(--line); padding-top: 12px; }
.change-panel h4 { margin: 0 0 8px; }
.change-panel .pending { background: #f5f8fc; border-radius: 8px; padding: 10px 12px; margin-bottom: 10px; }
.change-panel .trial, .change-panel .preview { border: 1px solid var(--line); border-radius: 8px; padding: 10px 12px; margin-top: 10px; display: grid; gap: 8px; }
.change-panel .cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 8px; }
.change-panel .acts { display: flex; gap: 8px; justify-content: flex-end; }
.change-panel .appts { margin: 0; padding-left: 18px; color: #a15c00; font-size: 13px; }
.change-panel .confirm { display: flex; gap: 6px; align-items: flex-start; font-size: 13px; }
.change-panel .sub { color: var(--muted); font-size: 13px; }
.change-panel .history { margin-top: 10px; }
</style>
