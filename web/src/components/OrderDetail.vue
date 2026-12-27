<script setup lang="ts">
import { ref, watch } from 'vue'
import { request } from '../api/client'
import { labels, orderError, orderWriter, type Order, type State } from '../api/order'
import { processFor, type Process } from '../api/workflow'
import QuoteDetails from './QuoteDetails.vue'
import CarPhoto from './CarPhoto.vue'

interface EventItem { seq:number, action:string, afterStatus:State, actorLabel:string, createdAt:string, reason?:string }
const actions: Record<string,string> = { SUBMIT:'提交预约', APPROVE:'审核通过', REJECT:'审核拒绝', EXPIRE:'预约过期',
  CANCEL:'取消预约', CHECKOUT:'办理出车', RETURN:'办理归还', SETTLE:'确认收款' }
const props = defineProps<{ id: string, admin: boolean }>()
const emit = defineEmits<{ updated: [], close: [] }>()
const order = ref<Order>()
const process = ref<Process>()
const events = ref<EventItem[]>([])
const dialog = ref<HTMLDialogElement>()
const reason = ref('')
const mode = ref('')
const busy = ref(false)
const error = ref('')
const write = orderWriter()
const modes: Record<string,string> = { APPROVE:'通过', REJECT:'拒绝', CANCEL:'取消预约' }
function path() { return (props.admin ? '/admin' : '') + '/orders/' + props.id }
watch(() => [props.id,props.admin], async (_,__,invalidate) => {
  let current = true
  invalidate(() => { current = false })
  order.value = undefined
  error.value = mode.value = reason.value = ''
  try {
    const data = await request<Order>(path())
    if (!current) return
    const [timeline,flow] = await Promise.all([request<EventItem[]>(path() + '/events'), props.admin ? processFor(props.id) : undefined])
    if (current) { order.value = data; process.value = flow; events.value = timeline }
  } catch (e) { if (current) error.value = orderError(e) }
}, { immediate:true })

function choose(action:string) {
  mode.value = action
  reason.value = error.value = ''
  dialog.value?.showModal()
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const note = reason.value.trim()
    if (mode.value === 'CANCEL') await write(path() + '/cancel', { reason: note })
    else await write(path() + '/decision', { decision:mode.value, reason:note || undefined })
    dialog.value?.close()
    emit('updated')
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <div class="split title page-title">
    <h2>订单 {{ order?.orderNo }}</h2>
    <button class="soft" @click="emit('close')">← 返回列表</button>
  </div>
  <p v-if="error && !order" class="error" role="alert">{{ error }}</p>
  <p v-else-if="!order">正在加载…</p>
  <div v-else class="two">
    <section class="box">
      <div class="split"><h2>{{ order.model }}</h2><span class="tag">{{ labels[order.status] }}</span></div>
      <p>{{ order.startDate }} 取车　→　{{ order.endDate }} 归还　·　天津中心店</p>
      <div v-if="['PENDING','APPROVED'].includes(order.status)" class="row">
        <template v-if="admin && order.status === 'PENDING'">
          <button class="go" @click="choose('APPROVE')">审核通过</button>
          <button class="danger" @click="choose('REJECT')">拒绝</button>
        </template>
        <button class="soft" @click="choose('CANCEL')">取消预约</button>
      </div>
      <hr>
      <h3>订单时间轴</h3>
      <div class="timeline">
        <div v-for="e in events" :key="e.seq" class="event">
          <b>{{ labels[e.afterStatus] }}</b>　<span class="sub">第 {{ e.seq }} 步 · {{ e.actorLabel }} · {{ new Date(e.createdAt).toLocaleString('zh-CN') }}</span>
          <p>{{ actions[e.action] || e.action }}{{ e.action === 'SUBMIT' ? ' · ¥' + order.total : '' }}{{ e.reason ? ' · ' + e.reason : '' }}</p>
        </div>
      </div>
      <details v-if="process">
        <summary>审批轨迹 · {{ process.currentNode ? '当前节点为管理员审批' : '已结束' }}</summary>
        <p v-for="step in process.history" :key="step.node">{{ actions[step.node] }} · {{ step.handledBy || '系统' }} · {{ new Date(step.completedAt).toLocaleString('zh-CN') }}</p>
        <span class="sub">流程实例 {{ process.instanceId }}</span>
      </details>
    </section>
    <section class="box">
      <h3>价格快照</h3>
      <QuoteDetails :quote="order.quote" :start="order.startDate" />
      <div v-if="order.overdueAmount" class="split">逾期补收<strong>¥{{ order.overdueAmount }}</strong></div>
      <div v-if="order.settlement" class="split">已入账 · {{ order.settlement.receiptNo }}<strong>¥{{ order.settlement.paidAmount }}</strong></div>
      <CarPhoto :model="order.model" />
    </section>
  </div>
  <dialog ref="dialog" @cancel="busy && $event.preventDefault()">
    <form @submit.prevent="submit">
      <div class="split"><h2>{{ modes[mode] }}</h2><button type="button" :disabled="busy" aria-label="关闭" @click="dialog?.close()">×</button></div>
      <p>{{ order?.model }}　{{ order?.startDate }} 至 {{ order?.endDate }}</p>
      <label>{{ mode === 'APPROVE' ? '审核意见（选填）' : '原因（必填）' }}
        <textarea v-model="reason" rows="3" maxlength="300" :disabled="busy" :required="mode !== 'APPROVE'" />
      </label>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <button class="go full" :disabled="busy || (mode !== 'APPROVE' && !reason.trim())">确认{{ modes[mode] }}</button>
    </form>
  </dialog>
</template>
