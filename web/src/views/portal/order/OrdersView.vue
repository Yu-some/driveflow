<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request } from '../../../api/client'
import { labels, orderError, type Page, type Order, type State } from '../../../api/order'
import OrderDetail from '../../../components/OrderDetail.vue'

import { useStores } from '../../../api/stores'
import { useSession } from '../../../stores/session'
const { name } = useStores()
const branch = useSession().user?.storeId
const props = defineProps<{ desk?: boolean }>()
const route = useRoute()
const router = useRouter()
const admin = computed(() => !!route.meta.admin)
const states: State[] = ['PENDING','APPROVED','RENTING','RETURNED','SETTLED','REJECTED','CANCELLED','EXPIRED']
const status = ref('')
const number = ref('')
const selected = ref('')
const page = ref(1)
const data = ref<Page<Order>>()
const counts = ref<number[]>([])
const error = ref('')
let latest = 0

async function load(index = 1) {
  const token = ++latest
  page.value = index
  data.value = undefined
  error.value = ''
  const params = new URLSearchParams({ page: String(index), size: '10' })
  if (status.value) params.set('status', status.value)
  if (number.value.trim()) params.set('orderNo', number.value.trim())
  try {
    const result = await request<Page<Order>>((admin.value ? '/admin' : '') + '/orders?' + params)
    if (token === latest) data.value = result
    if (props.desk && !counts.value.length) {
      const totals = await Promise.all(states.slice(0,3).map(s => request<Page<Order>>('/admin/orders?size=1&status=' + s)))
      counts.value = totals.map(t => t.total)
    }
  } catch (e) { if (token === latest) error.value = orderError(e) }
}
function filter(s: string) {
  status.value = s
  void load()
}
function open(id?: string) {
  router.replace({path:route.path, query:{id}})
}
watch(() => route.fullPath, () => {
  selected.value = typeof route.query.id === 'string' && /^\d+$/.test(route.query.id) ? route.query.id : ''
  if (!selected.value) { counts.value = []; void load(page.value) }
}, { immediate:true })
function due(order: Order) {
  return (Number(order.total) + Number(order.overdueAmount || 0)).toFixed(2)
}
function when(order: Order) {
  if (order.startAt && order.endAt) {
    const f = (v: string) => v.slice(5, 16).replace('T', ' ')
    return `${f(order.startAt)} → ${f(order.endAt)}`
  }
  return `${order.startDate} / ${order.endDate}`
}
</script>
<template>
  <div class="wrap">
    <OrderDetail v-if="selected" :id="selected" :admin="admin" @close="open()" @updated="open()" />
    <template v-else>
      <div class="split title">
        <h2>{{ desk ? '业务工作台' : admin ? '订单管理' : '我的订单' }}</h2>
        <button v-if="admin && !branch" class="soft" @click="router.push('/admin/tasks')">查看审批任务</button>
        <button v-else class="soft" @click="router.push('/portal/vehicles')">继续选车</button>
      </div>
      <div v-if="desk" class="grid">
        <div v-for="(s,i) in states.slice(0,3)" :key="s" class="box split">
          {{ labels[s] }}<button class="soft" @click="filter(s)">{{ counts[i] ?? '…' }}　→</button>
        </div>
      </div>
      <div class="tabs pad">
        <button :class="{on:!status}" @click="filter('')">全部</button>
        <button v-for="s in states" :key="s" :class="{on:status === s}" @click="filter(s)">{{ labels[s] }}</button>
      </div>
      <form v-if="!desk" class="row lookup" @submit.prevent="load()">
        <input v-model="number" aria-label="订单编号" placeholder="输入完整订单编号" maxlength="32">
        <button class="soft">查询</button>
      </form>
      <section class="box">
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-else-if="!data">正在查询…</p>
        <div v-else-if="!data.items.length" class="empty">暂无符合条件的订单。
          <button v-if="!admin" class="soft" @click="router.push('/portal/vehicles')">挑选车辆</button>
        </div>
        <template v-else>
          <div class="scroll">
            <table>
              <thead><tr><th>订单编号</th><th>车辆</th><th>取车 / 归还</th><th>应收</th><th>进度</th><th>操作</th></tr></thead>
              <tbody>
                <tr v-for="item in data.items" :key="item.id">
                  <td class="order-no">{{ item.orderNo }}</td><td>{{ item.model }}</td>
                  <td>{{ when(item) }}<br>{{ name(item.pickupStoreId) }} → {{ name(item.returnStoreId) }}</td><td>¥{{ due(item) }}</td>
                  <td><span class="tag">{{ labels[item.status] }}</span></td>
                  <td><button class="soft" @click="open(item.id)">{{ admin ? '办理' : '查看详情' }}</button>
                    <button v-if="!admin && item.status === 'RENTING'" class="soft" @click="router.push('/portal/trip/' + item.id)">用车服务</button>
                    <button v-else-if="!admin && ['RETURNED','SETTLED'].includes(item.status)" class="soft"
                      @click="router.push('/portal/trip/' + item.id)">服务工单</button></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-if="data.total > 10" class="split">
            <button :disabled="page === 1" @click="load(page-1)">上一页</button>第 {{ page }} 页 · 共 {{ data.total }} 条
            <button :disabled="page * 10 >= data.total" @click="load(page+1)">下一页</button>
          </div>
        </template>
      </section>
    </template>
  </div>
</template>
<style scoped>
.lookup { margin-bottom: 16px; }
.lookup input { width: min(340px,68%); }
.order-no { font-size: 14px; }
@media(max-width:800px) {
  thead { display:none; }
  tr { display:grid; grid-template-columns:1fr auto; align-items:center; border-bottom:1px solid var(--line); padding:10px 0; }
  td { padding:4px 0; border:0; }
  .order-no, td:nth-child(3) { grid-column:1/-1; white-space:normal; overflow-wrap:anywhere; font-size:13px; }
  td:nth-child(2) { grid-row:2; font-weight:700; }
  td:nth-child(5) { grid-row:2; grid-column:2; }
}
</style>
