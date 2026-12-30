<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ApiError, request } from '../api/client'
import { orderError, type Order, type Quote } from '../api/order'
import { useStores } from '../api/stores'
import { bookingOffers, type Plan, type ChangeLine } from '../api/pricing'
import QuoteDiff from './QuoteDiff.vue'
import HandoverForm from './HandoverForm.vue'
import SwapEvidenceView, { type SwapEvidence } from './SwapEvidenceView.vue'
import { loadAuthorizedPreview, uploadError, uploadImage } from '../api/file'

interface Change {
  id: number, orderId: number, kind: 'MODIFY'|'EXTEND'|'SWAP', status: string, orderVersion: number,
  newStartAt?: string | null, newEndAt?: string | null, newReturnStoreId?: number | null,
  newVehicleId?: number | null, delta: string, releaseAppointments: number[], releaseConfirmed: boolean,
  reason?: string | null, createdAt?: string, decidedAt?: string | null, newQuote?: Quote, validUntil?: string,
  swapEvidence?: SwapEvidence | null, lines?: ChangeLine[],
}
interface Appt { id: number, storeId: number, appointmentDate: string, startHour: number, status: string }
interface SwapCandidate { id: string, model: string, category: string, dailyPrice: string }
interface QuoteView {
  kind: string, orderVersion: number, originalPayable: string, proposedPayable: string, delta: string,
  originalQuote: Quote, proposedQuote: Quote, affectedAppointments: Appt[], releaseRequired: boolean, validUntil: string,
  lines: ChangeLine[],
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
const canWithdraw = computed(() => props.admin && pending.value?.kind === 'SWAP'
  && (!props.branch || props.branch === props.order.pickupStoreId))
const canPropose = computed(() => props.admin && timed.value && ['APPROVED', 'RENTING'].includes(props.order.status)
  && !pending.value && (!props.branch || props.branch === props.order.pickupStoreId))

const kind = ref<'MODIFY'|'EXTEND'>('MODIFY')
const newStart = ref('')
const newEnd = ref('')
const returnStoreId = ref<number>()
const plans = ref<Plan[]>([])
const planVersionId = ref<number>()
const preview = ref<QuoteView>()
const quoteExpired = ref(false)
const releaseConfirm = ref(false)
const simulatePaymentFailure = ref(false)
const reason = ref('')
const swapVehicleId = ref('')
const swapCandidates = ref<SwapCandidate[]>([])
const sides = [['original', '原车交接'], ['replacement', '替代车交接']] as const
type Side = typeof sides[number][0]
const inspection = () => ({ mileageKm: undefined as number | undefined, condition: '', photoIds: [] as string[] })
const swapEvidence = ref({ original: inspection(), replacement: inspection() })
const swapPhotos = ref<Record<string, string>>({})
const photoBusy = ref(false)
const photoError = ref('')
const canSubmitSwap = computed(() => !!swapVehicleId.value && sides.every(([side]) => {
  const data = swapEvidence.value[side]
  return typeof data.mileageKm === 'number' && data.mileageKm >= 0 && !!data.condition.trim() && data.photoIds.length > 0
}))
let disposed = false
const loadingCandidates = ref(false)
const candidateError = ref('')
const actionError = ref('')

const money = (v: string) => '¥' + Number(v).toFixed(2)
const local = (v?: string | null) => v ? v.slice(0, 16) : ''
const offset = (v: string) => v.length === 16 ? v + ':00+08:00' : v
const expiryText = (value: string) => new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
watch([newStart, newEnd, returnStoreId, planVersionId], () => { preview.value = undefined; releaseConfirm.value = false })
watch(() => preview.value?.validUntil, (expiry, _, cleanup) => {
  const remaining = expiry ? Date.parse(expiry) - Date.now() : 0
  quoteExpired.value = !!expiry && remaining <= 0
  if (expiry && remaining > 0) {
    const timer = window.setTimeout(() => { quoteExpired.value = true }, remaining)
    cleanup(() => window.clearTimeout(timer))
  }
})
watch(() => pending.value?.validUntil, (expiry, _, cleanup) => {
  if (!expiry) return
  const timer = window.setTimeout(() => { void load() }, Math.max(0, Date.parse(expiry) - Date.now()) + 100)
  cleanup(() => window.clearTimeout(timer))
})
watch(canModify, async allowed => {
  if (allowed) plans.value = (await bookingOffers().catch(() => ({ protectionPlans: [] }))).protectionPlans
}, { immediate: true })
const deltaText = computed(() => {
  if (!preview.value) return ''
  const d = Number(preview.value.delta)
  return d > 0 ? `需补 ${money(preview.value.delta)}` : d < 0 ? `应退 ${money(String(Math.abs(d)))}` : '无差额'
})

async function load() {
  try {
    list.value = await request<Change[]>((props.admin ? '/admin' : '') + `/orders/${props.order.id}/changes`)
    const ids = [...new Set(list.value.flatMap(change =>
      change.swapEvidence ? [change.swapEvidence.original, change.swapEvidence.replacement].flatMap(item => item.photoIds) : []))]
    await Promise.all(ids.filter(id => !swapPhotos.value[id]).map(previewSwapPhoto))
  } catch (e) { error.value = orderError(e) }
}
async function previewSwapPhoto(id: string) {
  const url = await loadAuthorizedPreview(id).catch(() => '')
  if (!url) return
  if (disposed || swapPhotos.value[id]) URL.revokeObjectURL(url)
  else swapPhotos.value[id] = url
}
async function pickSwapPhotos(side: Side, event: Event) {
  const input = event.target as HTMLInputElement
  const draft = swapEvidence.value[side]
  const photos = Array.from(input.files ?? [])
  input.value = ''
  if (photos.length + draft.photoIds.length > 8) {
    photoError.value = '每辆车最多上传 8 张车况照片。'
    return
  }
  photoBusy.value = true
  photoError.value = ''
  try {
    for (const photo of photos) {
      const { id } = await uploadImage(photo, 'HANDOVER')
      draft.photoIds.push(id)
      await previewSwapPhoto(id)
    }
  } catch (e) { photoError.value = uploadError(e) }
  finally { photoBusy.value = false }
}
onBeforeUnmount(() => {
  disposed = true
  Object.values(swapPhotos.value).forEach(url => URL.revokeObjectURL(url))
})
function resetForm() {
  kind.value = props.order.status === 'APPROVED' ? 'MODIFY' : 'EXTEND'
  newStart.value = local(props.order.startAt)
  newEnd.value = local(props.order.endAt)
  returnStoreId.value = props.order.returnStoreId
  planVersionId.value = undefined
  preview.value = undefined
  releaseConfirm.value = false
  simulatePaymentFailure.value = false
  reason.value = ''
  swapVehicleId.value = ''
  swapEvidence.value = { original: inspection(), replacement: inspection() }
  actionError.value = ''
}
watch(() => [props.order.id, props.order.orderVersion, props.order.status, props.order.startAt, props.order.endAt], () => {
  resetForm()
  void load()
}, { immediate: true })

watch([canPropose, () => props.order.id, () => props.order.orderVersion],
  async ([enabled, orderId], _, cleanup) => {
    swapCandidates.value = []
    swapVehicleId.value = ''
    candidateError.value = ''
    loadingCandidates.value = enabled
    if (!enabled) return
    const controller = new AbortController()
    cleanup(() => controller.abort())
    try {
      const result = await request<SwapCandidate[]>(`/admin/orders/${orderId}/swap-candidates`, {
        signal: AbortSignal.any([controller.signal, AbortSignal.timeout(12000)]),
      })
      if (!controller.signal.aborted) swapCandidates.value = result
    } catch (e) {
      if (!controller.signal.aborted) candidateError.value = orderError(e)
    } finally {
      if (!controller.signal.aborted) loadingCandidates.value = false
    }
  }, { immediate: true })

function target(k: 'MODIFY'|'EXTEND') {
  return k === 'EXTEND'
    ? { endAt: offset(newEnd.value) }
    : { startAt: offset(newStart.value), endAt: offset(newEnd.value), returnStoreId: returnStoreId.value,
        planVersionId: planVersionId.value }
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
  if (!preview.value || quoteExpired.value || busy.value) return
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
  } catch (e) {
    actionError.value = orderError(e)
    if (e instanceof ApiError && e.code === 'CHANGE_QUOTE_EXPIRED') quoteExpired.value = true
  }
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
      body: JSON.stringify({ decision, reason: reason.value,
        simulatePaymentFailure: decision === 'APPROVE' && simulatePaymentFailure.value ? true : undefined }),
    })
    emit('changed')
    await load()
  } catch (e) {
    actionError.value = orderError(e)
    if (e instanceof ApiError && e.code === 'CHANGE_QUOTE_EXPIRED') await load()
  }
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
  if (busy.value || photoBusy.value || !canSubmitSwap.value) return
  busy.value = true
  actionError.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/changes`, {
      method: 'POST',
      headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ vehicleId: swapVehicleId.value, reason: reason.value, evidence: swapEvidence.value }),
    })
    emit('changed')
    await load()
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
async function closeSwap(withdraw: boolean) {
  if (!pending.value || busy.value || !reason.value.trim()) return
  busy.value = true
  actionError.value = ''
  try {
    const path = `${withdraw ? '/admin' : ''}/orders/${props.order.id}/changes/${pending.value.id}`
    await request(path + (withdraw ? '/withdraw-swap' : '/reject-swap'), {
      method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ reason: reason.value }),
    })
    reason.value = ''
    emit('changed')
    await load()
  } catch (e) { actionError.value = orderError(e) }
  finally { busy.value = false }
}
defineExpose({ canConfirm })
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
        <span v-if="pending.kind === 'SWAP'">　故障换车，原合同价格不变</span>
        <span v-else>　差价 {{ money(pending.delta) }}（{{ Number(pending.delta) >= 0 ? (pending.kind === 'EXTEND' ? '续租差额待补款' : '补款') : '退款' }}）</span>
      </p>
      <p v-if="pending.validUntil" class="sub">报价有效至 {{ expiryText(pending.validUntil) }}（北京时间）</p>
      <p v-if="pending.reason" class="sub">说明：{{ pending.reason }}</p>
      <QuoteDiff v-if="pending.lines?.length" :lines="pending.lines" />
      <SwapEvidenceView v-if="pending.swapEvidence" :evidence="pending.swapEvidence" :photos="swapPhotos" />

      <template v-if="canConfirm">
        <button type="button" class="go" :disabled="busy || !pending.swapEvidence" @click="confirmSwap">确认接受替代车辆</button>
        <p v-if="!pending.swapEvidence" class="sub">这笔换车提议缺少两车交接凭证，可拒绝后请门店重新提交。</p>
        <p class="sub">确认后原车转入维保，订单车辆与报价按新方案更新。</p>
      </template>
      <template v-if="canConfirm || canWithdraw">
        <label>{{ canWithdraw ? '撤回原因' : '拒绝换车原因' }}
          <textarea v-model="reason" rows="2" maxlength="300" :disabled="busy" />
        </label>
        <button type="button" class="danger" :disabled="busy || !reason.trim()" @click="closeSwap(canWithdraw)">
          {{ canWithdraw ? '撤回换车提议' : '拒绝换车' }}
        </button>
      </template>
      <template v-if="canDecide">
        <label>审核意见（拒绝时必填）
          <textarea v-model="reason" rows="2" maxlength="300" :disabled="busy" />
        </label>
        <p v-if="pending.kind === 'EXTEND'" class="sub">通过后续租立即生效，续租差额不自动补扣；由用户在收银台主动补款，结清前无法完成结算。</p>
        <label v-if="pending.kind === 'MODIFY' && Number(pending.delta) !== 0" class="confirm">
          <input v-model="simulatePaymentFailure" type="checkbox" :disabled="busy">
          模拟已付款订单的差额补退失败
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
      <label v-if="plans.length">保障方案
        <select v-model="planVersionId" :disabled="busy">
          <option :value="undefined">{{ props.order.quote.protectionPlan ? '沿用 ' + props.order.quote.protectionPlan : '沿用原保障选择' }}</option>
          <option v-for="plan in plans" :key="plan.id" :value="plan.id">{{ plan.name }} · ¥{{ plan.dailyFee }}/天</option>
        </select>
      </label>
      <button class="soft" :disabled="busy">试算新行程</button>
    </form>

    <form v-if="canExtend" class="trial" @submit.prevent="trial">
      <strong>在租续租</strong>
      <label>新的约定归还时刻（北京时间）<input v-model="newEnd" type="datetime-local" step="1800" :disabled="busy" required></label>
      <button class="soft" :disabled="busy">试算续租费用</button>
      <p class="sub">续租只对新增时段按原计价版本与保障方案计费，不重复收取整备费与异地费。审批通过后仅更新租期与应付，续租差额不自动扣款，请在收银台主动补款；还车结算前必须补齐。</p>
    </form>

    <div v-if="preview" class="preview">
      <p class="split"><span>原价</span><strong>{{ money(preview.originalPayable) }}</strong></p>
      <p class="split"><span>新价</span><strong>{{ money(preview.proposedPayable) }}</strong></p>
      <p class="split"><span>差额</span><strong>{{ deltaText }}</strong></p>
      <QuoteDiff :lines="preview.lines" />
      <p v-if="kind === 'EXTEND'" class="sub">续租审批通过后只更新租期和应付金额，不自动扣款；请在“支付、押金与结算”收银台主动补款，还车结算前必须结清。</p>
      <p v-if="quoteExpired" class="error" role="status">报价已过期，请重新试算。</p>
      <p v-else class="sub">报价有效至 {{ expiryText(preview.validUntil) }}（北京时间）</p>
      <ul v-if="preview.affectedAppointments.length" class="appts">
        <li v-for="a in preview.affectedAppointments" :key="a.id">
          将释放还车预约：{{ a.appointmentDate }} {{ String(a.startHour).padStart(2, '0') }}:00 到 {{ name(a.storeId) }}
        </li>
      </ul>
      <label v-if="preview.releaseRequired" class="confirm">
        <input v-model="releaseConfirm" type="checkbox" :disabled="busy">
        我同意释放以上还车预约，并在续租生效后重新预约还车
      </label>
      <button type="button" class="go" :disabled="busy || quoteExpired || (preview.releaseRequired && !releaseConfirm)" @click="submit">
        提交{{ kind === 'MODIFY' ? '改单' : '续租' }}申请
      </button>
    </div>

    <form v-if="canPropose && !canConfirm" class="trial" @submit.prevent="proposeSwap">
      <strong>故障换车（保留合同价格，无需补差价）</strong>
      <p v-if="loadingCandidates" class="sub">正在查询本店剩余租期可用的替代车辆…</p>
      <p v-else-if="candidateError" class="error" role="alert">{{ candidateError }}</p>
      <p v-else-if="!swapCandidates.length" class="sub">本店暂时没有可用替代车辆，请联系门店人工处理。取车前也可在订单中取消。</p>
      <template v-else>
        <div class="cols">
          <label>替代车辆
            <select v-model="swapVehicleId" :disabled="busy" required>
              <option value="" disabled>选择本店可用车辆</option>
              <option v-for="car in swapCandidates" :key="car.id" :value="car.id">
                {{ car.model }} · {{ car.category }} · {{ money(car.dailyPrice) }}/日 · 编号 {{ car.id }}
              </option>
            </select>
          </label>
          <label>换车原因<input v-model="reason" maxlength="300" placeholder="如：原车故障" :disabled="busy" required></label>
        </div>
        <div v-if="swapVehicleId" class="cols">
          <section v-for="[side, label] in sides" :key="side">
            <h5>{{ label }}</h5>
            <HandoverForm mode="SWAP" v-model:mileage-km="swapEvidence[side].mileageKm"
              v-model:reason="swapEvidence[side].condition" :busy="busy" :photo-busy="photoBusy"
              :photo-error="''" :photo-count="swapEvidence[side].photoIds.length" :previews="swapEvidence[side].photoIds.map(id => ({ id, url: swapPhotos[id] }))"
              @pick="pickSwapPhotos(side, $event)"
              @remove="id => { swapEvidence[side].photoIds = swapEvidence[side].photoIds.filter(photo => photo !== id) }" />
          </section>
        </div>
        <p v-if="photoError" class="error" role="alert">{{ photoError }}</p>
        <button class="soft" :disabled="busy || photoBusy || !canSubmitSwap">向用户提出换车方案</button>
        <p class="sub">同车型类别优先显示，替代车日租价须不低于原车。用户确认后生效。</p>
      </template>
    </form>

    <details v-if="list.length" class="history">
      <summary>变更记录（{{ list.length }}）</summary>
      <div v-for="c in list" :key="c.id" class="sub">
        <p>
        #{{ c.id }} {{ kindLabels[c.kind] }} · {{ statusLabels[c.status] }} · 差价 {{ money(c.delta) }}
        <template v-if="c.newEndAt"> · 新归还 {{ c.newEndAt.slice(5,16).replace('T',' ') }}</template>
        <template v-if="c.newVehicleId"> · 替代车辆 {{ c.newVehicleId }}</template>
        <template v-if="c.reason"> · {{ c.reason }}</template>
        </p>
        <SwapEvidenceView v-if="c.swapEvidence && c.status !== 'PENDING'" :evidence="c.swapEvidence" :photos="swapPhotos" />
      </div>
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
