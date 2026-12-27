<script setup lang="ts">
import { ref, watch } from 'vue'
import { request } from '../api/client'
import { labels, orderError, orderWriter, type Order } from '../api/order'
import { processFor, type Process } from '../api/workflow'
import QuoteDetails from './QuoteDetails.vue'

const props = defineProps<{ id: string, admin: boolean }>()
const emit = defineEmits<{ updated: [], close: [] }>()
const order = ref<Order>()
const process = ref<Process>()
const reason = ref('')
const mode = ref('')
const busy = ref(false)
const error = ref('')
const write = orderWriter()
const modes: Record<string, string> = { APPROVE: '通过', REJECT: '拒绝', CANCEL: '取消预约' }
function path() {
  return (props.admin ? '/admin' : '') + '/orders/' + props.id
}
watch(() => [props.id, props.admin], async (_, __, invalidate) => {
  let current = true
  invalidate(() => { current = false })
  order.value = undefined
  process.value = undefined
  error.value = mode.value = reason.value = ''
  try {
    const [data, flow] = await Promise.all([
      request<Order>(path()), props.admin ? processFor(props.id) : undefined,
    ])
    if (current) {
      order.value = data
      process.value = flow
    }
  } catch (e) { if (current) error.value = orderError(e) }
}, { immediate: true })

function choose(action: string) {
  mode.value = action
  reason.value = error.value = ''
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const note = reason.value.trim()
    if (mode.value === 'CANCEL') await write(path() + '/cancel', { reason: note })
    else await write(path() + '/decision', { decision: mode.value, reason: note || undefined })
    emit('updated')
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <section class="panel">
    <div class="bar"><h2>订单详情</h2><button :disabled="busy" @click="emit('close')">收起</button></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-else-if="!order">正在加载…</p>
    <template v-if="order">
      <div class="entry bar"><strong>{{ order.model }} · {{ order.startDate }} 至 {{ order.endDate }}</strong>
        <span class="tag">{{ labels[order.status] }}</span></div>
      <p>订单号　{{ order.orderNo }}</p>
      <p v-if="order.reason" class="notice">原因　{{ order.reason }}</p>
      <details><summary>查看费用明细 · ¥{{ order.total }}</summary>
        <QuoteDetails :quote="order.quote" :start="order.startDate" />
      </details>
      <p v-if="order.overdueAmount">逾期补收 ¥{{ order.overdueAmount }}</p>
      <p v-if="order.settlement">收款凭证 {{ order.settlement.receiptNo }}　实收 ¥{{ order.settlement.paidAmount }}</p>
      <div v-if="process" class="entry">
        <h2>审批轨迹</h2>
        <ol>
          <li v-for="step in process.history" :key="step.node">
            {{ step.node === 'SUBMIT' ? '提交预约' : step.result === 'APPROVED' ? '审批通过' : labels[step.result] }}
            · {{ step.handledBy || '系统' }} · {{ new Date(step.completedAt).toLocaleString('zh-CN') }}
          </li>
          <li v-if="process.currentNode"><b class="tag">当前节点 · 管理员审批</b></li>
        </ol>
        <small>流程实例　{{ process.instanceId }}</small>
      </div>
      <div v-if="!mode && ['PENDING', 'APPROVED'].includes(order.status)" class="fields">
        <template v-if="admin && order.status === 'PENDING'">
          <button class="primary" @click="choose('APPROVE')">审批通过</button>
          <button class="danger" @click="choose('REJECT')">拒绝</button>
        </template>
        <button @click="choose('CANCEL')">取消预约</button>
      </div>
      <form v-if="mode" class="entry" @submit.prevent="submit">
        <label>{{ modes[mode] }}{{ mode === 'APPROVE' ? '意见（选填）' : '原因（必填）' }}
          <textarea v-model="reason" maxlength="300" :disabled="busy" :required="mode !== 'APPROVE'" />
        </label>
        <div class="fields">
          <button class="primary" :disabled="busy || (mode !== 'APPROVE' && !reason.trim())">确认{{ modes[mode] }}</button>
          <button type="button" :disabled="busy" @click="choose('')">返回</button>
        </div>
      </form>
    </template>
  </section>
</template>
