<script setup lang="ts">
import PhotoPicker from './PhotoPicker.vue'
import PaymentQr from './PaymentQr.vue'
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { request, sessionToken } from '../api/client'
import { orderError, pickupGuide as getPickupGuide, savePickupGuide, type Order, type PickupGuide } from '../api/order'
import { uploadUserImage, loadAuthorizedPreview } from '../api/file'
import { useStores } from '../api/stores'
import { createPaymentSession, pay, type PaymentChannel, type PaymentSession } from '../api/payment'

interface Invoice { id: number, title: string, taxNo?: string, amount: string, status: string, reason?: string }
interface AfterRental { outstanding: string, operatorId: number, reviewerId?: number, responseNote?: string, decisionNote?: string, respondedAt?: string, decidedAt?: string, id: number, type: string, status: string, amount: string, reason: string, evidenceFileId?: number, handoverId?: number, serviceRequestId?: number }
interface SelfSub { id: number, orderId: number, kind: string, status: string, submittedAt: string, mileageKm: number, energyLevel?: string, conditionNote: string, parkingSpot?: string, rejectReason?: string, handoverId?: number, photoIds: string[] }
interface Cap { selfCheckout: boolean, selfReturn: boolean }
interface HandoverOption { photoIds: number[], id: number, kind: string, occurredAt: string, mileageKm: number, condition: string }
interface ServiceRequestOption { id: number, type: string, status: string, description: string, createdAt: string }
interface AfterRentalTargets { handovers: HandoverOption[], serviceRequests: ServiceRequestOption[] }

const props = defineProps<{ order: Order, admin: boolean, branch?: number }>()
const emit = defineEmits<{ changed: [] }>()
const route = useRoute()
const { stores } = useStores()
const pickupStore = computed(() => stores.value.find(store => store.id === props.order.pickupStoreId))
const returnStore = computed(() => stores.value.find(store => store.id === props.order.returnStoreId))
const error = ref('')
const busy = ref(false)
const invoices = ref<Invoice[]>([])
const cases = ref<AfterRental[]>([])
const subs = ref<SelfSub[]>([])
const capPickup = ref<Cap>({ selfCheckout: false, selfReturn: false })
const capReturn = ref<Cap>({ selfCheckout: false, selfReturn: false })
const adminReason = ref('')

const invoiceTitle = ref('')
const invoiceTax = ref('')
const caseType = ref('DAMAGE')
const caseAmount = ref<number>()
const caseReason = ref('')
const caseEvidence = ref<number>()
const caseHandoverId = ref<number | null>(null)
const caseServiceRequestId = ref<number | null>(null)
const handoverOptions = ref<HandoverOption[]>([])
const serviceRequestOptions = ref<ServiceRequestOption[]>([])

const pickupGuideInfo = ref<PickupGuide>()
const pickupSpotInput = ref('')
const pickupInstructionsInput = ref('')
const guideBusy = ref(false)
const guideError = ref('')
const guideNotice = ref('')

const mileageKm = ref<number>()
const energyLevel = ref('')
const condition = ref('')
const parkingSpot = ref('')
const photoIds = ref<string[]>([])
const photoBusy = ref(false)
const photoError = ref('')
const previews = ref<Record<string, string>>({})
const simulateFailure = ref(false)
const now = ref(Date.now())
let clockTimer: number | undefined
onMounted(() => {
  clockTimer = window.setInterval(() => { now.value = Date.now() }, 1000)
})
onUnmounted(() => {
  if (clockTimer !== undefined) window.clearInterval(clockTimer)
})
const casePayTarget = ref<number>()
const caseChannel = ref<PaymentChannel>('WECHAT')
const caseSession = ref<PaymentSession>()
const casePaying = ref(false)
const casePayError = ref('')
const caseChannels: { value: PaymentChannel, label: string, short: string }[] = [
  { value: 'WECHAT', label: '微信支付', short: '微' },
  { value: 'ALIPAY', label: '支付宝', short: '支' },
  { value: 'UNIONPAY', label: '云闪付', short: '云' },
]
const caseChannelLabel: Record<string, string> = { WECHAT: '微信支付', ALIPAY: '支付宝', UNIONPAY: '云闪付' }
const caseRemaining = computed(() => caseSession.value
  ? Math.max(0, Math.floor((Date.parse(caseSession.value.expiresAt) - now.value) / 1000)) : 0)
const caseExpired = computed(() => !!caseSession.value
  && (caseSession.value.status !== 'PENDING' || caseRemaining.value <= 0))
const caseCountdown = computed(() => {
  const total = caseRemaining.value
  return `${String(Math.floor(total / 60)).padStart(2, '0')}:${String(total % 60).padStart(2, '0')}`
})
watch(caseChannel, () => { caseSession.value = undefined; casePayError.value = '' })
const selfServiceBlock = ref<HTMLElement>()

const money = (v: string) => '¥' + Number(v).toFixed(2)
const kindLabels: Record<string, string> = { CHECKOUT: '自助取车', RETURN: '自助还车' }
const statusLabels: Record<string, string> = { PENDING_REVIEW: '待复核', APPROVED: '已通过', REJECTED: '已退回', CANCELLED: '已失效' }
const caseTypeLabels: Record<string, string> = { DAMAGE: '车损', VIOLATION: '违章', OTHER: '其他' }
const caseStatusLabels: Record<string, string> = { OPEN: '待用户确认', CONFIRMED: '待核定', DISPUTED: '待总部复核', DUE: '待补款', PAID: '补款完成', DEDUCTED: '已扣款', WAIVED: '已豁免' }
const invoiceStatusLabels: Record<string, string> = { PENDING: '待开具', ISSUED: '已开具', REJECTED: '已拒绝' }
const serviceRequestTypeLabels: Record<string, string> = { FAULT: '故障', ACCIDENT: '事故', RESCUE: '模拟救援', SUPPORT: '客服' }
const serviceRequestStatusLabels: Record<string, string> = { SUBMITTED: '待受理', ACCEPTED: '处理中', CLOSED: '已办结' }

const timed = computed(() => !!(props.order.startAt && props.order.endAt))
const pendingSub = computed(() => subs.value.find(s => s.orderId === Number(props.order.id)
  && s.kind === 'RETURN' && s.status === 'PENDING_REVIEW'))
const selfPickupOffered = computed(() => !props.admin && props.order.status === 'APPROVED' && capPickup.value.selfCheckout)
// 自然日订单只能取车当天自助出车，和服务端 startDate 等于上海当天日期的校验保持一致。
const shanghaiToday = computed(() => new Date(now.value + 8 * 3600_000).toISOString().slice(0, 10))
const canSelfCheckout = computed(() => {
  if (!selfPickupOffered.value) return false
  if (!timed.value) return !!props.order.startDate && props.order.startDate === shanghaiToday.value
  return !!props.order.startAt && new Date(props.order.startAt).getTime() <= now.value
})
const selfPickupWaiting = computed(() => selfPickupOffered.value && !canSelfCheckout.value
  && (timed.value || (!!props.order.startDate && props.order.startDate > shanghaiToday.value)))
const pickupOpenText = computed(() => {
  if (!timed.value) return props.order.startDate ?? ''
  const raw = props.order.startAt
  if (!raw) return ''
  const value = new Date(raw)
  if (Number.isNaN(value.getTime())) return ''
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  }).format(value).replaceAll('/', '-')
})
const pickupOpenLabel = computed(() => timed.value ? '约定取车时间' : '约定取车日期')
const canSelfReturn = computed(() => !props.admin && props.order.status === 'RENTING' && capReturn.value.selfReturn && !pendingSub.value)
const canReview = computed(() => props.admin && !!pendingSub.value && (!props.branch || props.branch === props.order.returnStoreId))
const canCase = computed(() => props.admin && ['RETURNED', 'SETTLED'].includes(props.order.status) && (!props.branch || props.branch === props.order.returnStoreId))
const canEditGuide = computed(() => props.admin && ['PENDING', 'APPROVED'].includes(props.order.status)
  && (!props.branch || props.branch === props.order.pickupStoreId))
// 从“审核通过”弹窗进入时滚动到自助取车表单；等待门店能力查询和订单加载完成后执行。
watch(() => [route.query.selfService, route.query.view, selfPickupOffered.value, canSelfCheckout.value] as const, async () => {
  if (route.query.selfService !== '1' || route.query.view !== 'service' || !selfPickupOffered.value) return
  await nextTick()
  // 订单详情已打开时，路由的 scrollBehavior 会在本次查询参数变化后把页面滚回顶部，
  // 等两帧再滚动，避免刚发起的平滑滚动被它取消。
  window.requestAnimationFrame(() => window.requestAnimationFrame(() => {
    if (route.query.selfService !== '1' || route.query.view !== 'service' || !selfPickupOffered.value) return
    selfServiceBlock.value?.scrollIntoView({ block: 'start', behavior: 'smooth' })
  }))
}, { immediate: true })

async function load() {
  try {
    const base = props.admin ? '/admin' : ''
    const [inv, cs, ss, guide] = await Promise.all([
      request<Invoice[]>(`${base}/orders/${props.order.id}/invoices`),
      request<AfterRental[]>(`${base}/orders/${props.order.id}/after-rental-cases`),
      request<SelfSub[]>(`/orders/${props.order.id}/self-handovers`),
      getPickupGuide(props.order.id).catch(() => null),
    ])
    invoices.value = inv
    cases.value = cs
    subs.value = ss
    pickupGuideInfo.value = guide ?? undefined
    pickupSpotInput.value = guide?.pickupSpot ?? ''
    pickupInstructionsInput.value = guide?.pickupInstructions ?? ''
    capPickup.value = await request<Cap>(`/stores/${props.order.pickupStoreId}/self-service`).catch(() => ({ selfCheckout: false, selfReturn: false }))
    capReturn.value = await request<Cap>(`/stores/${props.order.returnStoreId}/self-service`).catch(() => ({ selfCheckout: false, selfReturn: false }))
    if (props.admin) {
      const targets = await request<AfterRentalTargets>(`/admin/orders/${props.order.id}/after-rental-targets`).catch(() => null)
      handoverOptions.value = targets?.handovers ?? []
      serviceRequestOptions.value = targets?.serviceRequests ?? []
      // 当前订单的待复核记录已经由 /orders/{id}/self-handovers 返回，不再混入门店其他订单的申请。
    }
    for (const s of subs.value) {
      for (const id of s.photoIds ?? []) {
        if (!previews.value[id]) previews.value[id] = await loadAuthorizedPreview(String(id)).catch(() => '')
      }
    }
    for (const c of cases.value) {
      const key = c.evidenceFileId ? String(c.evidenceFileId) : ''
      if (key && !previews.value[key]) previews.value[key] = await loadAuthorizedPreview(key).catch(() => '')
    }
  } catch (e) { error.value = orderError(e) }
}
watch(() => [props.order.id, props.order.orderVersion, props.order.status], () => {
  error.value = ''
  caseSession.value = undefined
  casePayTarget.value = undefined
  casePayError.value = ''
  void load()
}, { immediate: true })

async function openContract(version?: number) {
  error.value = ''
  try {
    const res = await fetch(`/api/v1/orders/${props.order.id}/contract${version ? '?version=' + version : ''}`, {
      headers: { Authorization: 'Bearer ' + sessionToken() },
    })
    if (!res.ok) throw new Error('合同生成失败')
    const html = await res.text()
    const w = window.open('', '_blank')
    if (w) { w.document.write(html); w.document.close() }
  } catch (e) { error.value = e instanceof Error ? e.message : '合同生成失败' }
}

async function applyInvoice() {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    await request(`/orders/${props.order.id}/invoices`, { method: 'POST', body: JSON.stringify({ title: invoiceTitle.value, taxNo: invoiceTax.value }) })
    invoiceTitle.value = ''; invoiceTax.value = ''
    emit('changed'); await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
async function decideInvoice(id: number, decision: 'ISSUE' | 'REJECT') {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/invoices/${id}/decision`, { method: 'POST', body: JSON.stringify({ decision, reason: adminReason.value }) })
    adminReason.value = ''
    emit('changed'); await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
async function openCase() {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/after-rental-cases`, { method: 'POST', body: JSON.stringify({
      type: caseType.value, amount: caseAmount.value ?? 0, reason: caseReason.value, evidenceFileId: caseEvidence.value || null,
      handoverId: caseHandoverId.value ?? undefined, serviceRequestId: caseServiceRequestId.value ?? undefined,
    }) })
    caseAmount.value = undefined; caseReason.value = ''; caseEvidence.value = undefined
    caseHandoverId.value = null; caseServiceRequestId.value = null
    emit('changed'); await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
const appeals = ref<Record<number, string>>({})
async function respondCase(id: number, decision: 'CONFIRM' | 'DISPUTE') {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await request(`/orders/${props.order.id}/after-rental-cases/${id}/response`, {
      method: 'POST', body: JSON.stringify({ decision, reason: decision === 'DISPUTE' ? appeals.value[id] : undefined }),
    })
    emit('changed')
    await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
async function requestCaseQr(c: AfterRental) {
  if (casePaying.value) return
  casePayTarget.value = c.id
  casePaying.value = true
  casePayError.value = ''
  try {
    caseSession.value = await createPaymentSession(props.order.id, {
      kind: 'CASE', channel: caseChannel.value, caseId: c.id,
    })
  } catch (e) {
    caseSession.value = undefined
    casePayError.value = orderError(e)
  } finally { casePaying.value = false }
}
async function confirmCaseQr(c: AfterRental) {
  if (casePaying.value || !caseSession.value || caseExpired.value) return
  casePaying.value = true
  casePayError.value = ''
  try {
    await pay(props.order.id, 'CASE', props.order.orderVersion, undefined,
      caseSession.value.id, caseSession.value.channel, c.id)
    caseSession.value = undefined
    casePayTarget.value = undefined
    emit('changed')
    await load()
  } catch (e) {
    casePayError.value = orderError(e)
  } finally { casePaying.value = false }
}
async function decideCase(id: number, decision: 'DEDUCT' | 'WAIVE') {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/after-rental-cases/${id}/decision`, { method: 'POST', body: JSON.stringify({ decision, reason: adminReason.value }) })
    adminReason.value = ''
    emit('changed'); await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}

async function pickPhoto(e: Event) {
  const files = Array.from((e.target as HTMLInputElement).files ?? [])
  if (!files.length) return
  photoBusy.value = true; photoError.value = ''
  try {
    for (const file of files) {
      const { id } = await uploadUserImage(file, 'HANDOVER')
      photoIds.value.push(id)
    }
  } catch (err) { photoError.value = err instanceof Error ? err.message : '照片上传失败' }
  finally { photoBusy.value = false; (e.target as HTMLInputElement).value = '' }
}

async function saveGuide() {
  if (guideBusy.value) return
  guideBusy.value = true; guideError.value = ''; guideNotice.value = ''
  try {
    pickupGuideInfo.value = await savePickupGuide(props.order.id, {
      pickupSpot: pickupSpotInput.value.trim(),
      pickupInstructions: pickupInstructionsInput.value.trim() || undefined,
    })
    guideNotice.value = '取车指引已保存，司机付款后可在订单中查看。'
    emit('changed')
  } catch (e) { guideError.value = orderError(e) }
  finally { guideBusy.value = false }
}

async function submitSelf(kind: 'CHECKOUT' | 'RETURN') {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    await request(`/orders/${props.order.id}/${kind === 'CHECKOUT' ? 'self-checkout' : 'self-return'}`, {
      method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ vehicleId: props.order.vehicleId, orderVersion: props.order.orderVersion, mileageKm: Number(mileageKm.value), energyLevel: energyLevel.value || undefined,
        condition: condition.value, parkingSpot: parkingSpot.value || undefined, photoIds: photoIds.value,
        simulateFailure: simulateFailure.value }),
    })
    mileageKm.value = undefined; energyLevel.value = ''; condition.value = ''; parkingSpot.value = ''; photoIds.value = []
    simulateFailure.value = false
    emit('changed'); await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
async function decideSelf(submissionId: number, decision: 'APPROVE' | 'REJECT', maintenance = false) {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    await request(`/admin/orders/${props.order.id}/self-returns/${submissionId}/decision`, {
      method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ decision, reason: adminReason.value, maintenance }),
    })
    adminReason.value = ''
    emit('changed'); await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
const pendingCases = computed(() => cases.value.filter(item => ['OPEN','DUE'].includes(item.status)).length)
defineExpose({ pendingCases })
</script>

<template>
  <section class="panel after-sales">
    <h3>单据与自助服务</h3>
    <p v-if="!admin && !error && !pickupGuideInfo && !pickupStore?.directions && !returnStore?.directions
      && !canSelfCheckout && !selfPickupWaiting && !canSelfReturn && !pendingSub && order.status !== 'SETTLED' && !invoices.length && !cases.length" class="sub">
      当前没有需要办理的事项。如需取还车帮助，请联系门店。
    </p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-if="pickupGuideInfo || canEditGuide" class="block">
      <h4>订单取车指引</h4>
      <template v-if="canEditGuide">
        <div class="cols">
          <label>具体车位<input v-model="pickupSpotInput" maxlength="120" :disabled="guideBusy" placeholder="如 B1-A12"></label>
          <label>操作说明（选填）<input v-model="pickupInstructionsInput" maxlength="500" :disabled="guideBusy" placeholder="如：从东门进，至前台取钥匙"></label>
        </div>
        <div class="row-actions">
          <button type="button" class="soft" :disabled="guideBusy || !pickupSpotInput.trim()" @click="saveGuide">
            {{ guideBusy ? '正在保存…' : '保存取车指引' }}
          </button>
          <span class="sub">交车前可修改；司机完成付款后在订单中看到此指引。</span>
        </div>
        <p v-if="guideError" class="error" role="alert">{{ guideError }}</p>
        <p v-if="guideNotice" class="success" role="status">{{ guideNotice }}</p>
        <p v-if="pickupGuideInfo" class="sub">当前已保存：{{ pickupGuideInfo.pickupSpot }}<template v-if="pickupGuideInfo.pickupInstructions"> · {{ pickupGuideInfo.pickupInstructions }}</template></p>
      </template>
      <template v-else-if="pickupGuideInfo">
        <p><b>具体车位：</b>{{ pickupGuideInfo.pickupSpot }}</p>
        <p v-if="pickupGuideInfo.pickupInstructions"><b>操作说明：</b>{{ pickupGuideInfo.pickupInstructions }}</p>
      </template>
    </div>
    <div v-if="pickupStore?.directions || returnStore?.directions" class="block">
      <h4>取还车指引</h4>
      <p v-if="pickupStore?.directions"><b>取车 · {{ pickupStore.name }}：</b>{{ pickupStore.directions }}</p>
      <p v-if="returnStore?.directions"><b>还车 · {{ returnStore.name }}：</b>{{ returnStore.directions }}</p>
    </div>

    <div class="row-actions">
      <button type="button" class="soft" @click="openContract()">查看 / 打印当前租赁单</button>
      <button type="button" class="soft" @click="openContract(1)">初始版本租赁单</button>
      <span class="sub">浏览器打印可另存为 PDF；历史版本按当时报价快照出具。</span>
    </div>

    <!-- 自助交接：用户提交 -->
    <div v-if="canSelfCheckout || selfPickupWaiting || canSelfReturn" id="self-service" ref="selfServiceBlock" class="block">
      <h4>{{ selfPickupOffered ? '自助取车（模拟解锁）' : '自助还车（提交后待门店复核）' }}</h4>
      <p v-if="selfPickupWaiting" class="sub">订单已审核通过，自助取车将在{{ pickupOpenLabel }} {{ pickupOpenText }} 开放。到达后本页会显示办理表单；请先完成付款与押金冻结。</p>
      <p v-else-if="canSelfReturn" class="sub">提交照片不会立即释放车辆，门店复核通过后才生成归还凭证并按提交时刻计费。</p>
      <template v-if="canSelfCheckout || canSelfReturn">
        <div class="cols">
          <label>里程表读数（km）<input v-model.number="mileageKm" type="number" min="0" :disabled="busy" required></label>
          <label>油量 / 电量<input v-model="energyLevel" maxlength="4" placeholder="如 65%" :disabled="busy"></label>
          <label>{{ canSelfCheckout ? '停车位置' : '还车停车位置' }}<input v-model="parkingSpot" maxlength="80" placeholder="如 B1-A12" :disabled="busy"></label>
          <label>车况 / 异常说明<input v-model="condition" maxlength="500" :disabled="busy" required></label>
        </div>
        <label>外观与仪表照片（PNG/JPEG，≤5MiB）
          <PhotoPicker :count="photoIds.length" :disabled="busy" :uploading="photoBusy" @pick="pickPhoto" />
        </label>
        <p v-if="photoError" class="error">{{ photoError }}</p>
        <label class="confirm-check"><input v-model="simulateFailure" type="checkbox" :disabled="busy">
          演练模拟解锁/锁车失败（失败不产生记录、不出车；可转人工）</label>
        <button type="button" class="go" :disabled="busy || photoBusy || !photoIds.length || !condition.trim() || mileageKm == null"
          @click="submitSelf(canSelfCheckout ? 'CHECKOUT' : 'RETURN')">
          {{ canSelfCheckout ? '确认模拟解锁并出车' : '提交自助还车资料' }}
        </button>
        <p class="sub">演示环境不会联系真实车锁；资料无效或状态不符时不会出车。</p>
      </template>
    </div>

    <!-- 自助交接：待复核 -->
    <div v-if="pendingSub" class="block">
      <h4>待复核自助还车 · #{{ pendingSub.id }}</h4>
      <p>提交时刻 {{ pendingSub.submittedAt.slice(0,16).replace('T',' ') }}　里程 {{ pendingSub.mileageKm }} km　{{ pendingSub.energyLevel || '' }}　{{ pendingSub.conditionNote }}</p>
      <template v-if="canReview">
        <label>复核意见 / 退回原因
          <input v-model="adminReason" maxlength="300" :disabled="busy" placeholder="退回时必填；转维保时填写维修依据">
        </label>
        <div class="row-actions">
          <button type="button" class="danger" :disabled="busy || !adminReason.trim()" @click="decideSelf(pendingSub.id, 'REJECT')">退回补件</button>
          <button type="button" class="soft" :disabled="busy" @click="decideSelf(pendingSub.id, 'APPROVE', true)">通过并转维保</button>
          <button type="button" class="go" :disabled="busy" @click="decideSelf(pendingSub.id, 'APPROVE', false)">通过并计费</button>
        </div>
      </template>
      <p v-else class="sub">等待门店复核，期间车辆仍由本单占用，暂停续租与重复还车。</p>
    </div>
    <p v-if="subs.length" class="sub">自助记录：<template v-for="s in subs" :key="s.id"> #{{ s.id }} {{ kindLabels[s.kind] }} · {{ statusLabels[s.status] || s.status }}<template v-if="s.rejectReason">（{{ s.rejectReason }}）</template>　</template></p>
    <div v-if="subs.some(s => s.photoIds?.length)" class="photo-strip">
      <span class="sub">自助提交照片：</span>
      <template v-for="s in subs" :key="'sp' + s.id">
        <span v-for="id in s.photoIds" :key="id" class="shot"><img v-if="previews[id]" :src="previews[id]" alt="自助交接照片"></span>
      </template>
    </div>

    <!-- 发票 -->
    <div v-if="!admin && order.status === 'SETTLED'" class="block">
      <h4>申请电子发票（模拟）</h4>
      <div class="cols">
        <label>发票抬头<input v-model="invoiceTitle" maxlength="80" :disabled="busy" placeholder="个人或单位名称"></label>
        <label>税号（选填）<input v-model="invoiceTax" maxlength="40" :disabled="busy"></label>
      </div>
      <button type="button" class="soft" :disabled="busy || !invoiceTitle.trim()" @click="applyInvoice">提交开票申请</button>
    </div>
    <p v-for="i in invoices" :key="i.id" class="sub">
      发票 #{{ i.id }} · {{ i.title }} · {{ money(i.amount) }} · {{ invoiceStatusLabels[i.status] || i.status }}<template v-if="i.reason">（{{ i.reason }}）</template>
    </p>
    <template v-if="admin">
      <template v-for="i in invoices" :key="'d' + i.id">
        <div v-if="i.status === 'PENDING'" class="row-actions">
          <span class="sub">发票 #{{ i.id }} 待处理</span>
          <button type="button" class="danger" :disabled="busy || !adminReason.trim()" @click="decideInvoice(i.id, 'REJECT')">拒绝</button>
          <button type="button" class="go" :disabled="busy" @click="decideInvoice(i.id, 'ISSUE')">标记已开具</button>
        </div>
      </template>
    </template>

    <!-- 租后事项 -->
    <div v-if="cases.length || canCase" class="block">
      <h4>租后事项（车损 / 违章）</h4>
      <div v-for="c in cases" :key="c.id" class="case-line">
        <p><strong>#{{ c.id }} {{ caseTypeLabels[c.type] || c.type }}</strong> · {{ caseStatusLabels[c.status] || c.status }} · {{ money(c.amount) }} · {{ c.reason }}
          <span class="sub">（经办人编号 {{ c.operatorId }}<template v-if="c.evidenceFileId"> · 证据文件 {{ c.evidenceFileId }}</template><template v-if="c.handoverId"> · 交接 #{{ c.handoverId }}</template><template v-if="c.serviceRequestId"> · 工单 #{{ c.serviceRequestId }}</template>）</span></p>
        <div v-if="c.evidenceFileId && previews[String(c.evidenceFileId)]" class="evidence"><img :src="previews[String(c.evidenceFileId)]" alt="租后事项证据"></div>
        <p v-if="c.respondedAt" class="sub">用户反馈 · {{ c.respondedAt }}　{{ c.responseNote || '已确认' }}</p>
        <p v-if="c.reviewerId" class="sub">复核人 #{{ c.reviewerId }} · {{ c.decidedAt }}　{{ c.decisionNote }}</p>
        <div v-if="!admin && c.status === 'OPEN'" class="row-actions">
          <button type="button" class="go" :disabled="busy" @click="respondCase(c.id, 'CONFIRM')">确认金额并同意抵扣</button>
          <input v-model="appeals[c.id]" maxlength="300" placeholder="如有异议，请填写申诉原因">
          <button type="button" class="soft" :disabled="busy || !appeals[c.id]?.trim()" @click="respondCase(c.id, 'DISPUTE')">提交申诉</button>
        </div>
        <div v-if="c.status === 'DUE' && !admin" class="case-pay">
          <strong>剩余待付 {{ money(c.outstanding) }}</strong>
          <div class="pay-step">
            <span class="step-label">付款渠道</span>
            <div class="channel-row">
              <button v-for="ch in caseChannels" :key="ch.value" type="button" class="pay-channel"
                :class="[ch.value.toLowerCase(), { on: caseChannel === ch.value }]" :disabled="casePaying"
                @click="caseChannel = ch.value">
                <span class="channel-mark">{{ ch.short }}</span><span>{{ ch.label }}</span>
              </button>
            </div>
          </div>
          <div v-if="caseSession && casePayTarget === c.id" class="qr-panel">
            <div class="split qr-top">
              <b>{{ caseChannelLabel[caseSession.channel] }} · 租后赔偿补款</b>
              <span class="qr-pill">十分钟有效</span>
            </div>
            <PaymentQr :payload="caseSession.qrPayload" />
            <div class="qr-amount">{{ money(caseSession.amount) }}</div>
            <p class="sub">请使用{{ caseChannelLabel[caseSession.channel] }}扫码（模拟二维码，不会真实扣款）。</p>
            <p v-if="caseExpired" class="error" role="alert">二维码已过期，请刷新二维码后重新扫码。</p>
            <p v-else class="sub">剩余有效时间 <b>{{ caseCountdown }}</b></p>
            <div class="qr-actions">
              <button type="button" class="soft" :disabled="casePaying" @click="requestCaseQr(c)">刷新二维码</button>
              <button type="button" class="go" :disabled="casePaying || caseExpired" @click="confirmCaseQr(c)">模拟扫码支付成功</button>
            </div>
          </div>
          <button v-else type="button" class="go" :disabled="casePaying" @click="requestCaseQr(c)">
            {{ casePaying ? '正在生成…' : '生成模拟付款二维码' }}
          </button>
          <p v-if="casePayError" class="error" role="alert">{{ casePayError }}</p>
        </div>
        <p v-else-if="c.status === 'DUE'" class="sub">剩余待付 {{ money(c.outstanding) }}，请租车用户在订单详情中补款。</p>
        <div v-if="canCase && (['OPEN', 'CONFIRMED'].includes(c.status) || (!branch && c.status === 'DISPUTED'))" class="row-actions">
          <input v-model="adminReason" maxlength="300" :disabled="busy" placeholder="复核意见（处理申诉必填）">
          <button type="button" class="danger" :disabled="busy" @click="decideCase(c.id, 'WAIVE')">豁免</button>
          <button v-if="c.status !== 'OPEN'" type="button" class="go" :disabled="busy || (c.status === 'DISPUTED' && !adminReason.trim())" @click="decideCase(c.id, 'DEDUCT')">核定赔偿并抵扣可用押金</button>
        </div>
      </div>
      <template v-if="canCase">
        <div class="cols">
          <label>类型
            <select v-model="caseType" :disabled="busy">
              <option value="DAMAGE">车损</option><option value="VIOLATION">违章</option><option value="OTHER">其他</option>
            </select>
          </label>
          <label>模拟扣款金额<input v-model.number="caseAmount" type="number" min="0" step="0.01" :disabled="busy"></label>
          <label>本单交接照片（车损必选）
            <select v-model="caseEvidence" :disabled="busy">
              <option :value="undefined">选择凭证</option>
              <optgroup v-for="entry in handoverOptions" :key="entry.id" :label="'交接 #' + entry.id + ' · ' + entry.condition">
                <option v-for="photo in entry.photoIds" :key="photo" :value="photo">照片 #{{ photo }}</option>
              </optgroup>
            </select>
          </label>
        </div>
        <div class="cols">
          <label>关联交接凭证（选填）
            <select v-model="caseHandoverId" :disabled="busy">
              <option :value="null">不关联</option>
              <option v-for="h in handoverOptions" :key="h.id" :value="h.id">
                #{{ h.id }} {{ h.kind === 'OUT' ? '出车' : '归还' }} · {{ h.mileageKm }} km · {{ h.occurredAt.slice(0, 16).replace('T', ' ') }}
              </option>
            </select>
          </label>
          <label>关联原服务工单（选填）
            <select v-model="caseServiceRequestId" :disabled="busy">
              <option :value="null">不关联</option>
              <option v-for="s in serviceRequestOptions" :key="s.id" :value="s.id">
                #{{ s.id }} {{ serviceRequestTypeLabels[s.type] || s.type }} · {{ serviceRequestStatusLabels[s.status] || s.status }} · {{ s.description.slice(0, 30) }}
              </option>
            </select>
          </label>
        </div>
        <label>原因<textarea v-model="caseReason" rows="2" maxlength="300" :disabled="busy" placeholder="如：右后门划痕；违章 1 次 200 元"></textarea></label>
        <button type="button" class="soft" :disabled="busy || !caseReason.trim() || (caseType === 'DAMAGE' && !caseEvidence)" @click="openCase">登记租后事项</button>
        <p class="sub">租后扣款单独记账，保留原因、证据编号与经办人；无异常时押金已在结算时按约全额释放。</p>
      </template>
    </div>
  </section>
</template>

<style scoped>
.after-sales { margin-top: 14px; }
.after-sales h4 { margin: 10px 0 6px; }
.row-actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin: 8px 0; }
.block { border-top: 1px dashed var(--line); margin-top: 10px; padding-top: 8px; display: grid; gap: 8px; }
.cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 8px; }
.sub { color: var(--muted); font-size: 13px; }
.case-line p { margin: 0 0 4px; }
.confirm-check { display: flex; gap: 6px; align-items: center; font-size: 13px; }
.photo-strip { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin: 6px 0; }
.shot img { width: 64px; height: 64px; object-fit: cover; border-radius: 6px; }
.evidence img { max-width: 140px; border-radius: 6px; margin: 4px 0; }
.case-pay { display: grid; gap: 8px; width: 100%; margin: 6px 0; }
.case-pay .pay-step { display: grid; gap: 6px; }
.step-label { font-size: 13px; font-weight: 700; color: var(--muted, #78716c); }
.channel-row { display: flex; flex-wrap: wrap; gap: 8px; }
.pay-channel { display: inline-flex; align-items: center; gap: 6px; padding: 7px 11px; border: 1px solid var(--line, #d6d3d1); border-radius: 999px; background: #fff; color: inherit; cursor: pointer; font-weight: 600; }
.pay-channel.on { border-color: #075ed5; background: var(--soft, #eff6ff); box-shadow: 0 0 0 1px #075ed5; }
.pay-channel:disabled { opacity: .55; cursor: not-allowed; }
.channel-mark { display: inline-grid; place-items: center; width: 23px; height: 23px; border-radius: 7px; color: #fff; font-size: 13px; }
.pay-channel.wechat .channel-mark { background: #16a34a; }
.pay-channel.alipay .channel-mark { background: #2563eb; }
.pay-channel.unionpay .channel-mark { background: #c23b3b; }
.qr-panel { display: grid; gap: 8px; justify-items: center; padding: 14px; border: 1px solid var(--line, #e5e7eb); border-radius: 12px; background: var(--soft, #f8fafc); }
.qr-top { width: 100%; text-align: left; align-items: center; }
.qr-pill { padding: 3px 10px; border-radius: 14px; background: #eaf3ff; color: #1659ba; font-size: 12px; font-weight: 600; }
.qr-amount { font-size: 24px; font-weight: 800; line-height: 1.2; }
.qr-actions { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; width: 100%; }
.qr-actions button { flex: 1; min-width: 150px; }
.error { color: #c0392b; }
</style>
