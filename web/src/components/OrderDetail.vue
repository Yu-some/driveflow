<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request } from '../api/client'
import { labels, orderError, orderWriter, type Order, type State } from '../api/order'
import { processFor, type Process } from '../api/workflow'
import { vehicle, plus, type Vehicle } from '../api/vehicle'
import { checkout, returnCar } from '../api/handover'
import { settle } from '../api/settlement'
import { events as loadEvents } from '../api/trace'
import { uploadImage, loadAuthorizedPreview, uploadError } from '../api/file'
import { inboxChanged } from '../api/message'
import DriveIcon from './DriveIcon.vue'
import CarPhoto from './CarPhoto.vue'
import ReturnBooking from './ReturnBooking.vue'
import { useSession } from '../stores/session'
import { hourText, useStores } from '../api/stores'
import ApprovalFlow from './ApprovalFlow.vue'
import OrderReviewPanel from './OrderReviewPanel.vue'
import OrderChangePanel from './OrderChangePanel.vue'
import PaymentDesk from './PaymentDesk.vue'
import EarlyReturnRefundPanel from './EarlyReturnRefundPanel.vue'
import OrderAfterSalesPanel from './OrderAfterSalesPanel.vue'
import HandoverForm from './HandoverForm.vue'
import OrderBillPanel from './OrderBillPanel.vue'

const session = useSession()
const branch = session.user?.storeId
const { name } = useStores()
const maintenance = ref(false)
interface EventItem { seq:number, action:string, afterStatus:string, actorLabel:string, createdAt:string, reason?:string }
const actions: Record<string,string> = { RETURN_APPLY:'提交还车预约', RETURN_CANCEL:'撤销还车预约',
  RETURN_APPROVE:'还车预约通过', RETURN_REJECT:'还车预约被拒绝', RETURN_EXPIRE:'还车预约过期',
  SUBMIT:'提交预约', APPROVE:'审核通过', REJECT:'审核拒绝', EXPIRE:'预约过期',
  CANCEL:'取消预约', CHECKOUT:'办理出车', RETURN:'办理归还', SETTLE:'确认收款',
  CHANGE_SUBMIT:'提交改单申请', CHANGE:'改单生效', CHANGE_REJECT:'改单被拒绝',
  EXTEND_SUBMIT:'提交续租申请', EXTEND:'续租生效', EXTEND_REJECT:'续租被拒绝',
  SWAP_PROPOSE:'门店提出换车', SWAP:'换车确认生效', SWAP_REJECT:'用户拒绝换车', SWAP_WITHDRAW:'门店撤回换车',
  VEHICLE_REPAIR:'车辆送修，等待门店处理', FUNDS_PENDING:'退款或解押待重试',
  CASE_OPEN:'登记租后事项', CASE_CONFIRM:'用户确认赔偿', CASE_DISPUTE:'用户提出申诉',
  CASE_WAIVED:'豁免赔偿', CASE_DEDUCTED:'已从押金抵扣', CASE_DUE:'赔偿待补款', CASE_PAY:'赔偿补款完成',
  SELF_CHECKOUT:'自助取车', SELF_RETURN_SUBMIT:'提交自助还车',
  SELF_RETURN_APPROVE:'自助还车复核通过', SELF_RETURN_REJECT:'自助还车退回补件',
  PAYMENT_SUCCESS:'付款成功', REFUND_SUCCESS:'退款 / 押金处理', DEPOSIT_RELEASED:'押金解冻',
  EARLY_REFUND_REQUEST:'申请提前还车退款', EARLY_RETURN_REFUND:'提前还车退款',
  REMINDER_DUE_SOON:'到期归还提醒', REMINDER_OVERDUE:'逾期归还提醒' }
const props = defineProps<{ id: string, admin: boolean, focusChange?: boolean }>()
const emit = defineEmits<{ updated: [], close: [] }>()
const order = ref<Order>()
const car = ref<Vehicle>()
const refreshKey = ref(0)
const route = useRoute()
const router = useRouter()
const desk = ref<InstanceType<typeof PaymentDesk>>()
const service = ref<InstanceType<typeof OrderAfterSalesPanel>>()
const changes = ref<InstanceType<typeof OrderChangePanel>>()
const titles = {
  submitted:'预约已提交', payment:'支付与结算', costs:'费用明细', documents:'合同与凭证',
  records:'订单记录', change:'行程变更', returns:'预约还车', service:'取还车与售后服务', review:'订单评价',
}
type View = keyof typeof titles
const view = computed<View | undefined>(() => {
  const key = route.query.view
  const o = order.value
  if (props.admin || !o || typeof key !== 'string' || !Object.hasOwn(titles,key)) return
  if (key === 'submitted' && o.status !== 'PENDING') return
  if (key === 'returns' && (o.status !== 'RENTING' || o.selfReturnPending)) return
  if (key === 'change' && o.selfReturnPending) return
  if (key === 'review' && (o.status !== 'SETTLED' || session.user?.role !== 'USER')) return
  return key as View
})
function visit(target?: View) {
  const location = { path:route.path, query:{...route.query, view:target} }
  if (target) router.push(location)
  else router.replace(location)
}
function updated() {
  if (props.admin) return emit('updated')
  visit()
  refreshKey.value++
}
const fromTasks = computed(() => route.path === '/admin/tasks')
const flowDialog = ref<HTMLDialogElement>()
const process = ref<Process>()
const events = ref<EventItem[]>([])
const dialog = ref<HTMLDialogElement>()
const records = ref<HTMLElement>()
const changeSection = ref<HTMLElement>()
watch(changeSection, element => {
  if (!props.focusChange || !element) return
  element.focus({ preventScroll: true })
  element.scrollIntoView({ block: 'start' })
}, { flush: 'post' })
function showRecord() {
  records.value?.focus({ preventScroll:true })
  records.value?.scrollIntoView({ block:'center' })
}
const reason = ref('')
const mileageKm = ref<number>()
const energyLevel = ref('')
const simulateRefundFailure = ref(false)
const simulateReleaseFailure = ref(false)
const photoIds = ref<string[]>([])
const previews = ref<{ id: string, url: string }[]>([])
const photoError = ref('')
const photoBusy = ref(false)
const photoUrls = ref<Record<string,string>>({})
const mode = ref('')
const busy = ref(false)
const error = ref('')
const write = orderWriter()
const modes: Record<string,string> = { APPROVE:'通过', REJECT:'拒绝', CANCEL:'取消预约',
  CHECKOUT:'办理出车', RETURN:'办理还车', SETTLE:'确认收款' }
const steps = [
  { action:'SUBMIT', title:'提交预约', icon:'clipboard' },
  { action:'APPROVE', title:'管理员审批', icon:'person' },
  { action:'CHECKOUT', title:'取车', icon:'car' },
  { action:'RETURN', title:'还车', icon:'car' },
  { action:'SETTLE', title:'结算完成', icon:'wallet' },
]
const activeSteps: Partial<Record<State,string>> = {
  PENDING:'APPROVE', APPROVED:'CHECKOUT', RENTING:'RETURN', RETURNED:'SETTLE',
}
const progress = computed(() => {
  const stop = events.value.find(e => ['CANCEL','REJECT','EXPIRE'].includes(e.action))
  const stopAt = events.value.some(e => e.action === 'APPROVE') ? 'CHECKOUT' : 'APPROVE'
  return steps.map(step => {
    const done = events.value.find(e => e.action === step.action)
    const stopped = stop && step.action === stopAt
    const current = order.value && activeSteps[order.value.status] === step.action
    return {
      title: stopped ? statusLabel(stop.afterStatus) : step.title,
      time: stopped ? stop.createdAt : done?.createdAt,
      icon: stopped ? 'cross' : done ? 'tick' : step.icon,
      state: stopped ? 'stopped' : done ? 'done' : current ? 'current' : 'future',
    }
  })
})
const bookedReturn = computed(() => {
  const item = order.value?.appointment
  return item && (item.status === 'PENDING' || item.status === 'APPROVED') ? item : undefined
})
const returnLabel = computed(() => bookedReturn.value ? '已预约' : '预约还车')
const nextAction = computed(() => {
  const o = order.value
  if (!o) return ''
  switch (o.status) {
    case 'PENDING': return '预约已提交，等待门店管理员审批。'
    case 'APPROVED': return `约定取车时间为 ${dateTime(o.startAt)}，可在取车前后各 2 小时内到${name(o.pickupStoreId)}办理出车；未取车保留至约定取车后 2 小时或约定归还时刻（取较早者）。`
    case 'RENTING': {
      const slot = bookedReturn.value
      if (slot) {
        const state = slot.status === 'PENDING' ? '待门店审核' : '已通过'
        return `还车预约${state} · ${name(slot.storeId)} · ${slot.appointmentDate} ${hourText(slot.startHour)}–${hourText(slot.startHour + 1)}`
      }
      return `请于 ${dateTime(o.endAt)} 到${name(o.returnStoreId)}办理还车手续。`
    }
    case 'RETURNED': return '车辆已归还，等待门店确认收款。'
    default: return ''
  }
})
const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone:'Asia/Shanghai', year:'numeric', month:'2-digit', day:'2-digit',
  hour:'2-digit', minute:'2-digit', second:'2-digit', hourCycle:'h23',
})
function dateTime(value:string) { return formatter.format(new Date(value)).replaceAll('/','-') }
const money = (amount:string) => '¥' + amount.replace(/\B(?=(\d{3})+\.)/g, ',')
const statusLabel = (status:string) => labels[status as State]
const dayRates = computed(() => {
  const amounts = order.value?.quote.dailyAmounts ?? []
  const counts = new Map<string, number>()
  for (const amount of amounts) counts.set(amount,(counts.get(amount) ?? 0) + 1)
  return Array.from(counts, ([rate,count]) => money(rate) + ' × ' + count + ' 天').join(' + ')
})
function path() { return (props.admin ? '/admin' : '') + '/orders/' + props.id }
watch(() => props.admin || view.value === 'documents' ? order.value?.receipts : undefined, async (receipts, _, invalidate) => {
  let current = true
  invalidate(() => { current = false })
  photoUrls.value = {}
  const map: Record<string,string> = {}
  for (const receipt of receipts ?? []) {
    for (const id of receipt.photoIds ?? []) {
      if (!current) return
      if (!map[id]) {
        try { map[id] = await loadAuthorizedPreview(id) } catch { /* 无权限或凭证已失效时不展示 */ }
      }
    }
  }
  if (current) photoUrls.value = map
}, { immediate: true })
watch(() => [props.id,props.admin,refreshKey.value], async (_,__,invalidate) => {
  let current = true
  invalidate(() => { current = false })
  order.value = undefined
  car.value = undefined
  error.value = mode.value = reason.value = ''
  try {
    const data = await request<Order>(path())
    if (!current) return
    // 车辆下架后目录可能已不可读，订单快照仍可独立展示。
    void vehicle(data.vehicleId).then(value => {
      if (current && value.model === data.model) car.value = value
    }).catch(() => {})
    const [timeline,flow] = await Promise.all([loadEvents(props.id, props.admin), props.admin ? processFor(props.id) : undefined])
    if (current) { order.value = data; process.value = flow; events.value = timeline }
  } catch (e) { if (current) error.value = orderError(e) }
}, { immediate:true })
// 用户在订单详情页等待审批时，站内消息到达后重新拉取订单；审核通过后才会出现自助取车提醒和入口。
// 仅在当前订单仍待审核时刷新，避免其他站内消息清空已载入页面（如自助取车表单）的填写内容。
function refreshForInbox() {
  if (!props.admin && order.value?.status === 'PENDING') refreshKey.value++
}
onMounted(() => window.addEventListener(inboxChanged, refreshForInbox))
onUnmounted(() => window.removeEventListener(inboxChanged, refreshForInbox))

function choose(action:string) {
  maintenance.value = false
  mode.value = action
  reason.value = error.value = photoError.value = ''
  mileageKm.value = undefined
  energyLevel.value = ''
  simulateRefundFailure.value = false
  simulateReleaseFailure.value = false
  previews.value.forEach(p => URL.revokeObjectURL(p.url))
  photoIds.value = []
  previews.value = []
  dialog.value?.showModal()
}
async function onPhotoPick(e: Event) {
  const files = Array.from((e.target as HTMLInputElement).files ?? [])
  if (!files.length) return
  photoError.value = ''
  photoBusy.value = true
  try {
    for (const file of files) {
      const { id } = await uploadImage(file, 'HANDOVER')
      photoIds.value.push(id)
      const url = await loadAuthorizedPreview(id).catch(() => '')
      previews.value.push({ id, url })
    }
  } catch (err) { photoError.value = uploadError(err) }
  finally {
    photoBusy.value = false
    ;(e.target as HTMLInputElement).value = ''
  }
}
function removePhoto(id: string) {
  const target = previews.value.find(p => p.id === id)
  if (target) URL.revokeObjectURL(target.url)
  photoIds.value = photoIds.value.filter(x => x !== id)
  previews.value = previews.value.filter(p => p.id !== id)
}
function disabled() {
  if (photoBusy.value) return true
  if (mode.value === 'APPROVE' || mode.value === 'SETTLE') return false
  if (mode.value === 'CHECKOUT' || mode.value === 'RETURN') return mileageKm.value == null || !reason.value.trim()
  return !reason.value.trim()
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const note = reason.value.trim()
    if (mode.value === 'CANCEL') await write(path() + '/cancel', { reason: note, simulateRefundFailure: simulateRefundFailure.value })
    else if (mode.value === 'CHECKOUT' || mode.value === 'RETURN') {
      const input = {
        mileageKm: Number(mileageKm.value),
        condition: note,
        photoIds: photoIds.value, maintenance: maintenance.value, energyLevel: energyLevel.value || undefined,
      }
      if (mode.value === 'CHECKOUT') await checkout(props.id, input)
      else await returnCar(props.id, input)
    } else if (mode.value === 'SETTLE') {
      await settle(props.id, { simulateRefundFailure: simulateRefundFailure.value, simulateReleaseFailure: simulateReleaseFailure.value })
    } else {
      await write(path() + '/decision', { decision:mode.value, reason:note || undefined })
    }
    dialog.value?.close()
    emit('updated')
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <div class="detail-head split" :class="{ 'approval-head': fromTasks, 'customer-head': !admin, 'sub-head': !admin && view }">
    <div>
      <div class="crumb"><DriveIcon name="home" />{{ admin ? '业务工作台' : '个人中心' }}
        <span>›</span>{{ fromTasks ? '审批任务' : admin ? '订单管理' : '我的订单' }}<span>›</span><b>订单详情</b>
      </div>
      <h2>{{ view ? titles[view] : '订单详情' }}</h2>
    </div>
    <button v-if="view" class="back" @click="visit()">返回订单详情</button>
    <button v-else class="back" @click="emit('close')"><DriveIcon name="arrow" />返回{{ fromTasks ? '审批任务' : '订单列表' }}</button>
  </div>
  <p v-if="error && !order" class="error" role="alert">{{ error }}</p>
  <p v-else-if="!order">正在加载…</p>
  <section v-else-if="view === 'submitted'" class="box submitted">
    <DriveIcon name="tick" />
    <h3>预约提交成功，等待门店审核</h3>
    <p>{{ order.model }} · {{ order.orderNo }}</p>
    <p class="sub">审核结果可在我的订单中查看。</p>
    <button class="go" @click="visit()">查看订单</button>
    <button class="soft" @click="emit('close')">我的订单</button>
  </section>
  <div v-else class="order-grid" :class="{ approval: fromTasks, customer: !admin, secondary: view }">
    <div class="order-column">
      <section v-if="!view" class="overview">
        <DriveIcon name="clipboard" />
        <div>
          <h3>订单号 <span>{{ order.orderNo }}</span></h3>
          <p v-if="order.vehicleInRepair" role="alert">车辆送修中，请联系门店安排免费换车、改期或取消退款。</p>
          <p v-if="order.selfReturnPending" role="status">自助还车待复核。确认前暂停续租、改约和换车。</p>
          <p v-if="events[0]">下单时间　{{ dateTime(events[0].createdAt) }}</p>
        </div>
        <strong class="status" :class="order.status">
          <DriveIcon :name="['CANCELLED','EXPIRED','REJECTED'].includes(order.status) ? 'close' : order.status === 'PENDING' ? 'clock' : 'tick'" />
          {{ labels[order.status] }}
        </strong>
      </section>

      <section v-if="!view" class="panel progress-card">
        <div v-if="!admin" class="action-line">
          <span v-if="desk?.canInitial">请先完成支付及押金确认，再到店取车。</span>
          <span v-else-if="desk?.canBalance">还有待补款项，请核对账单。</span>
          <span v-else-if="!order.selfReturnPending && nextAction">{{ nextAction }}</span>
          <button v-if="desk?.canInitial || desk?.canBalance" class="go" @click="visit('payment')">
            {{ desk.canInitial ? '去支付' : '去补款' }}
          </button>
          <button v-else-if="order.status === 'RENTING' && !order.selfReturnPending"
              :class="bookedReturn ? 'booked' : 'go'" :title="bookedReturn ? '查看或修改还车预约' : undefined"
              @click="visit('returns')"><DriveIcon v-if="bookedReturn" name="tick" />{{ returnLabel }}</button>
          <button v-else-if="order.status === 'SETTLED' && session.user?.role === 'USER'" class="go" @click="visit('review')">订单评价</button>
          <button v-if="['CANCELLED','REJECTED','EXPIRED'].includes(order.status)" class="go" @click="router.push('/portal/vehicles')">重新选车</button>
          <button v-if="changes?.canConfirm" class="soft" @click="visit('change')">换车方案待确认 ›</button>
          <button v-if="service?.pendingCases" class="soft" @click="visit('service')">租后事项待处理（{{ service.pendingCases }}）›</button>
        </div>
        <div class="split">
          <h3><DriveIcon name="layers" />租赁流程</h3>
          <button v-if="process" class="trace" @click="flowDialog?.showModal()">审批轨迹 <span aria-hidden="true">›</span></button>
        </div>
        <ol class="steps" aria-label="租赁流程">
          <li v-for="(step,i) in progress" :key="i" :class="step.state"
            :aria-current="step.state === 'current' ? 'step' : undefined">
            <span class="node"><DriveIcon :name="step.icon" /></span>
            <b>{{ step.title }}</b>
            <time v-if="step.time" :datetime="step.time">{{ dateTime(step.time).slice(5,16) }}</time>
          </li>
        </ol>
      </section>

      <section v-if="!view" class="panel basics">
        <h3><DriveIcon name="info" />订单基本信息</h3>
        <dl>
          <div v-if="admin"><dt>租赁车辆</dt><dd>{{ order.model }}</dd></div>
          <div><dt>车辆编号</dt><dd>{{ order.vehicleId }}</dd></div>
          <div><dt>约定取车</dt><dd>{{ dateTime(order.startAt) }}</dd></div>
          <div><dt>约定归还</dt><dd>{{ dateTime(order.endAt) }}</dd></div>
          <div><dt>租赁类型</dt><dd>分时预约（每半小时一档）</dd></div>
          <div v-for="(label,i) in ['取车门店','还车门店']" :key="label">
            <dt>{{ label }}</dt><dd>{{ name(i ? order.returnStoreId : order.pickupStoreId) }} <DriveIcon name="pin" /></dd>
          </div>
        </dl>
      </section>
      <section v-if="(admin || view === 'returns') && order.status === 'RENTING' && !order.selfReturnPending" class="panel">
        <ReturnBooking :key="order.id" :order="order" :admin="admin" @updated="updated" />
      </section>
      <section v-if="!order.selfReturnPending" v-show="admin || view === 'change'" class="panel">
        <div ref="changeSection" tabindex="-1">
          <OrderChangePanel ref="changes" :order="order" :admin="admin" :branch="branch" @changed="refreshKey++" />
        </div>
      </section>

      <section v-if="admin || view === 'records'" ref="records" tabindex="-1" class="panel records">
        <h3><DriveIcon name="clock" />订单操作记录</h3>
        <ol class="timeline">
          <li v-for="e in events" :key="e.seq" :class="{ ended:['EXPIRE','CANCEL','REJECT'].includes(e.action) }">
            <span class="marker"><DriveIcon :name="['EXPIRE','CANCEL','REJECT'].includes(e.action) ? 'cross' : 'tick'" /></span>
            <div><b>{{ actions[e.action] || statusLabel(e.afterStatus) }}</b><span>{{ e.actorLabel }}</span>
              <time :datetime="e.createdAt">{{ dateTime(e.createdAt) }}</time></div>
            <p v-if="e.action === 'SUBMIT'">提交租车预约，租期 {{ dateTime(order.startAt) + ' 至 ' + dateTime(order.endAt) }}，原报价 {{ money(order.quote.total) }}</p>
            <p v-else-if="e.reason">{{ e.action === 'APPROVE' ? '审批意见' : '原因' }}　{{ e.reason }}</p>
            <p v-else-if="e.action.startsWith('REMINDER_')">系统按当前约定归还时间与订单版本生成的站内提醒。</p>
            <p v-else-if="e.action === 'PAYMENT_SUCCESS'">付款已成功登记，费用与押金明细见收银台。</p>
            <p v-else-if="['REFUND_SUCCESS','DEPOSIT_RELEASED'].includes(e.action)">退款或押金处理已登记，明细见收银台。</p>
            <p v-else>订单状态更新为{{ statusLabel(e.afterStatus) }}</p>
          </li>
          <li v-if="nextAction" class="next">
            <span class="marker" />
            <b>{{ labels[order.status] }}</b>
            <p>{{ nextAction }}</p>
          </li>
        </ol>
      </section>
    </div>

    <div class="order-column">
      <section v-if="!view" class="panel vehicle-info">
        <h3><DriveIcon name="car" />车辆信息</h3>
        <CarPhoto :model="order.model" :image-id="car?.imageIds[0]" />
        <div class="model">{{ order.model }} <span v-if="car">{{ car.category }}</span></div>
        <div class="specs">
          <span v-if="car"><DriveIcon name="person" />{{ car.seats }} 座</span>
          <span v-if="car"><DriveIcon name="car" />品牌 {{ car.brand }}</span>
          <span v-if="admin"><DriveIcon name="pin" />{{ name(order.pickupStoreId) }} → {{ name(order.returnStoreId) }}</span>
        </div>
      </section>

      <section v-if="!admin && !view" class="panel shortcuts">
        <div class="split"><b>订单金额</b><strong>{{ money(order.total) }}</strong></div>
        <p v-if="order.overdueAmount" class="sub">另有逾期补收 {{ money(order.overdueAmount) }}</p>
        <button @click="visit('costs')">费用明细</button>
        <button @click="visit('payment')">支付、押金与结算{{ ['RENTING','RETURNED'].includes(order.status) ? ' / 提前还车退款' : '' }}</button>
        <button @click="visit('documents')">合同、账单与交接凭证</button>
        <button v-if="!order.selfReturnPending" @click="visit('change')">行程变更</button>
        <button v-if="order.status === 'RENTING' && !order.selfReturnPending && desk?.canBalance" @click="visit('returns')">还车预约 · {{ bookedReturn ? '已预约' : '去预约' }}</button>
        <button @click="visit('service')">取还车指引、自助服务与售后</button>
        <button @click="visit('records')">订单记录</button>
      </section>
      <section v-if="admin || view === 'costs'" class="panel costs">
        <h3><DriveIcon name="coins" />价格明细</h3>
        <template v-if="order.quote.items?.length">
          <div v-for="(item,i) in order.quote.items.filter(item => item.code !== 'RELOCATION')" :key="i" class="charge">
            <span>{{ item.label }}<small v-if="Number(item.quantity) > 1"> × {{ item.quantity }}</small></span>
            <b :class="{ saving: item.amount.startsWith('-') }">{{ item.amount.startsWith('-') ? '− ' : '' }}{{ money(item.amount.replace(/^-/, '')) }}</b>
          </div>
          <div class="charge">异地还车费<b>{{ money(order.relocationFee) }}</b></div>
          <div v-if="order.quote.relocationFee && order.quote.relocationFee !== order.relocationFee" class="charge">
            <span>原报价异地费<small>仅留档，不重复计入</small></span><b>{{ money(order.quote.relocationFee) }}</b>
          </div>
          <div v-if="Number(order.earlyReturnRefund) > 0" class="charge">
            <span>提前还车退款<small>按实际租期重算</small></span><b class="saving">− {{ money(order.earlyReturnRefund!) }}</b>
          </div>
          <div class="total split">费用合计<strong>{{ money(order.total) }}</strong></div>
        </template>
        <template v-else>
          <div class="charge">
            <span>日租合计<small>{{ dayRates }}</small></span>
            <b>{{ money(order.quote.subtotal) }}</b>
          </div>
          <div v-if="Number(order.quote.discount) > 0" class="charge">
            <span>长租优惠（{{ (Number(order.quote.rate) * 10).toLocaleString('zh-CN') }} 折）</span>
            <b class="saving">− {{ money(order.quote.discount) }}</b>
          </div>
          <details>
            <summary>逐日明细 · 计价版本 V{{ order.quote.ruleVersion }} <DriveIcon name="down" /></summary>
            <div v-for="(amount,i) in order.quote.dailyAmounts" :key="i" class="split">
              {{ plus(order.startDate,i) }}<span>{{ money(amount) }}</span>
            </div>
          </details>
          <div class="charge">异地还车费<b>{{ money(order.relocationFee) }}</b></div>
          <div v-if="order.quote.relocationFee && order.quote.relocationFee !== order.relocationFee" class="charge">
            <span>原报价异地费<small>仅留档，不重复计入</small></span><b>{{ money(order.quote.relocationFee) }}</b>
          </div>
          <div v-if="Number(order.earlyReturnRefund) > 0" class="charge">
            <span>提前还车退款<small>按实际租期重算</small></span><b class="saving">− {{ money(order.earlyReturnRefund!) }}</b>
          </div>
          <div class="total split">费用合计<strong>{{ money(order.total) }}</strong></div>
        </template>
        <div v-if="order.overdueAmount" class="charge">逾期补收<b>{{ money(order.overdueAmount) }}</b></div>
        <div v-if="order.settlement" class="charge">
          <span>已入账<small>凭证号 {{ order.settlement.receiptNo }}</small></span>
          <b>{{ money(order.settlement.paidAmount) }}</b>
        </div>
      </section>

      <OrderBillPanel v-if="admin || view === 'documents'" :order="order" />
      <div v-show="admin || view === 'payment'">
        <PaymentDesk ref="desk" :key="refreshKey" :id="props.id" :admin="admin" :status="order.status" :order-version="order.orderVersion" @updated="updated" />
        <p v-if="!admin && !desk?.data" class="note">暂未获取到收银信息，请稍后再试。<button class="soft" @click="refreshKey++">重新加载</button></p>
      </div>
      <EarlyReturnRefundPanel v-if="view === 'payment' && ['RENTING', 'RETURNED'].includes(order.status)" :order="order" @updated="updated" />
      <OrderReviewPanel v-if="view === 'review' && order.status === 'SETTLED' && session.user?.role === 'USER'" :order-id="order.id" />
      <OrderAfterSalesPanel v-show="admin || view === 'service'" ref="service" :order="order" :admin="admin" :branch="branch" @changed="refreshKey++" />

      <section v-if="(admin || view === 'documents') && order.receipts?.length" class="panel receipts">
        <h3><DriveIcon name="order" />交接凭证</h3>
        <article v-for="(r, index) in order.receipts" :key="index" class="receipt">
          <div class="split">
            <b>{{ r.kind === 'OUT' ? '出车交接' : r.kind === 'IN' ? '归还交接' : '换车交接' }}</b>
            <time>{{ dateTime(r.occurredAt) }}</time>
          </div>
          <p><template v-if="r.kind !== 'SWAP' || r.swapChangeId">{{ r.swapChangeId ? '替代车里程' : '里程' }} {{ r.mileageKm }} km　</template><template v-if="r.energyLevel">油电 {{ r.energyLevel }}　</template>{{ r.condition }}</p>
          <div v-if="r.photoIds?.length" class="thumbs">
            <span v-for="id in r.photoIds" :key="id" class="thumb">
              <img v-if="photoUrls[id]" :src="photoUrls[id]" alt="交接凭证" />
            </span>
          </div>
        </article>
      </section>

      <section v-if="admin || (!view && ['PENDING','APPROVED'].includes(order.status))" class="panel operations">
        <button v-if="(!branch || branch === order.pickupStoreId) && ['PENDING','APPROVED'].includes(order.status)" class="outline" @click="choose('CANCEL')"><DriveIcon name="close" />取消预约</button>
        <template v-if="admin && (!branch || branch === order.pickupStoreId) && order.status === 'PENDING'">
          <button class="danger" @click="choose('REJECT')">拒绝</button>
          <button class="go" @click="choose('APPROVE')"><DriveIcon name="check" />审核通过</button>
        </template>
        <button v-if="admin && (!branch || branch === order.pickupStoreId) && order.status === 'APPROVED'" class="go" @click="choose('CHECKOUT')">办理出车</button>
        <button v-if="admin && (!branch || branch === order.returnStoreId) && order.status === 'RENTING'" class="go" @click="choose('RETURN')">办理还车</button>
        <button v-if="admin && (!branch || branch === order.returnStoreId) && order.status === 'RETURNED'" class="go" @click="choose('SETTLE')">确认收款</button>
        <button v-if="admin" class="soft" @click="showRecord"><DriveIcon name="order" />查看操作记录</button>
      </section>
    </div>
    <dialog v-if="process" ref="flowDialog" class="flow-modal" aria-label="审批轨迹">
      <button aria-label="关闭" class="dismiss" @click="flowDialog?.close()"><DriveIcon name="cross" /></button>
      <ApprovalFlow :flow="process" />
    </dialog>
  </div>
  <dialog ref="dialog" @cancel="busy && $event.preventDefault()">
    <form @submit.prevent="submit">
      <div class="split"><h2>{{ modes[mode] }}</h2><button type="button" :disabled="busy" aria-label="关闭" @click="dialog?.close()">×</button></div>
      <p>{{ order?.model }}　{{ order?.startDate }} 至 {{ order?.endDate }}</p>
      <HandoverForm v-if="mode === 'CHECKOUT' || mode === 'RETURN'" v-model:mileage-km="mileageKm"
        v-model:energy-level="energyLevel" v-model:reason="reason" v-model:maintenance="maintenance"
        :mode="mode" :busy="busy" :photo-busy="photoBusy" :photo-error="photoError" :previews="previews" :photo-count="photoIds.length"
        @pick="onPhotoPick" @remove="removePhoto" />
      <template v-else-if="mode !== 'SETTLE'">
        <label>{{ mode === 'APPROVE' ? '审核意见（选填）' : '原因（必填）' }}
          <textarea v-model="reason" rows="3" maxlength="300" :disabled="busy" :required="mode !== 'APPROVE'" />
        </label>
      </template>
      <template v-else>
        <p>核对租金与补收金额后确认入账，入账后不可重复收款。最终应付低于净已付时，结算会自动登记原路退款；模拟失败会留下待重试流水。</p>
        <label class="confirm-check"><input v-model="simulateRefundFailure" type="checkbox" :disabled="busy"> 演练：模拟退款失败（留待重试）</label>
        <label class="confirm-check"><input v-model="simulateReleaseFailure" type="checkbox" :disabled="busy"> 演练：模拟押金解押失败（留待重试）</label>
      </template>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <button class="go full" :disabled="busy || disabled()">确认{{ modes[mode] }}</button>
    </form>
  </dialog>
</template>

<style scoped src="../styles/order-detail.css"></style>
<style scoped>
.submitted { max-width:620px; text-align:center; margin:36px auto; padding:46px 18px }
.submitted .icon { color:#149b64; font-size:42px }
.submitted p,.submitted button { margin:12px 6px }
.customer-head,.customer:not(.secondary) { max-width:1024px; margin-inline:auto }
.customer-head { margin-block:14px 12px }
.customer-head.sub-head { max-width:820px }
.customer-head h2 { font-size:22px; margin-top:3px }
.customer-head .crumb { font-size:13px }
.customer-head .back { padding:6px 12px; font-size:14px }
.customer { margin:auto; font-size:14px; gap:14px }
.customer .order-column { gap:12px }
.customer .panel,.customer .overview { padding:14px 16px; border-radius:12px }
.customer .overview { min-height:0; gap:12px; background:linear-gradient(105deg,#e2efff,#f1f7ff) }
.customer .overview>.icon { width:32px; height:36px }
.customer .overview p { margin-top:3px; font-size:13px }
.customer .overview h3 span { font-size:16px; font-variant-numeric:tabular-nums }
.customer .status { font-size:14px; gap:5px; padding:6px 12px }
.customer h3 { font-size:16px; gap:6px }
.customer .steps { --size:29px; margin-top:12px }
.customer .node { font-size:13px }
.customer .steps b { margin-top:6px }
.customer .steps li+li:before { height:3px }
.customer .basics dl { margin:10px 0 0; gap:9px 16px; grid-template-columns:repeat(2,minmax(0,1fr)) }
.customer .basics dl div { grid-template-columns:4.6em minmax(0,1fr) }
.customer .basics dt { color:var(--muted) }
.customer .basics dd { font-variant-numeric:tabular-nums }
.customer .vehicle-info { display:grid; grid-template-columns:34% minmax(0,1fr); gap:4px 12px; align-items:center }
.customer .vehicle-info .photo { grid-row:span 2; width:100%; max-width:145px; margin:auto; aspect-ratio:1.75 }
.customer .vehicle-info h3 { display:none }
.customer .model { font-size:16px; flex-wrap:wrap; gap:6px }
.customer .model span { padding:2px 7px; font-size:12px }
.customer .specs { margin:0; font-size:13px; justify-content:flex-start; gap:4px 12px }
.customer .operations { padding:10px 16px }
.customer .operations button,.action-line button { padding:7px 12px }
@media(min-width:921px) {
  .customer:not(.secondary) { grid-template-columns:minmax(0,1.65fr) minmax(330px,1fr) }
}
@media(min-width:601px) {
  .customer .steps b { font-size:14px }
  .customer .steps time { font-size:12px }
}
@media(max-width:600px) {
  .customer { gap:10px }
  .customer .panel,.customer .overview { padding:12px }
  .customer .overview { gap:5px }
  .customer .overview p { grid-area:auto; grid-column:1/-1 }
  .customer .overview h3 span { font-size:14px }
  .customer .status { padding:4px 9px; font-size:13px }
  .customer .basics dl { gap:10px }
  .customer-head h2 { font-size:19px }
  .customer-head .back { font-size:13px; padding:6px 9px }
}
.action-line { display:flex; flex-wrap:wrap; gap:10px; align-items:center; margin-bottom:12px; color:#345373 }
.action-line .booked { display:inline-flex; align-items:center; gap:5px; background:#e6f7ee; color:#087444 }
.action-line .booked:hover { background:#d3f0e1 }
.action-line:empty { display:none }
.action-line span { flex:1; min-width:160px }
.shortcuts strong { font-size:21px; color:#075dcc }
.shortcuts button { display:flex; width:100%; align-items:center; justify-content:space-between; padding:8px 0; text-align:left; gap:8px;
  border-top:1px solid var(--line); border-radius:0; font-size:14px }
.shortcuts .split { margin-bottom:6px }
.shortcuts button:after { content:'›'; color:#57708f; font-size:18px }
.shortcuts button:hover { color:var(--blue) }
.secondary { display:block; max-width:820px }
.secondary .order-column:empty { display:none }
.secondary .panel { margin-bottom:14px }
.receipt + .receipt { margin-top: 14px; }
.receipt p { margin-top: 4px; font-size: 14px; color: var(--muted); }
.thumbs { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.thumb { position: relative; display: inline-block; }
.thumb img { width: 72px; height: 72px; object-fit: cover; border-radius: 8px; }
.thumb button { position: absolute; top: -6px; right: -6px; width: 18px; height: 18px; border: none; border-radius: 50%; background: var(--muted); color: #fff; line-height: 18px; cursor: pointer; }
</style>
