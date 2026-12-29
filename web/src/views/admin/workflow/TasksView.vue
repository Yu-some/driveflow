<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { tasks, type Task, type TaskKind, type TaskScope } from '../../../api/workflow'
import { orderError, type Page } from '../../../api/order'
import OrderDetail from '../../../components/OrderDetail.vue'
import { useSession } from '../../../stores/session'

const selected = ref('')
const branch = useSession().user?.storeId
const scope = ref<TaskScope>('PENDING')
const kind = ref<TaskKind>(branch ? 'MODIFY' : 'RESERVATION')
const kindLabels: Record<TaskKind, string> = { RESERVATION: '预约审批', MODIFY: '取车前改单', EXTEND: '在租续租' }
const statuses: Record<string, string> = { PENDING: '待审核', APPROVED: '已生效', REJECTED: '已拒绝', CANCELLED: '已取消', EXPIRED: '已过期' }
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
const page = ref(1)
const result = ref<Page<Task>>()
const error = ref('')
let latest = 0
async function load(tab: TaskScope, index = 1) {
  const token = ++latest
  selected.value = error.value = ''
  scope.value = tab
  page.value = index
  result.value = undefined
  try {
    const data = await tasks(tab, index, kind.value)
    if (token === latest) result.value = data
  } catch (e) { if (token === latest) error.value = orderError(e) }
}
function filterKind(value: TaskKind) {
  kind.value = value
  void load(scope.value)
}
onMounted(() => load(scope.value))
</script>

<template>
  <section class="wrap">
    <OrderDetail v-if="selected" :id="selected" :focus-change="kind !== 'RESERVATION'" admin
      @close="load(scope)" @updated="load(scope)" />
    <template v-else>
      <div class="split title"><h2>审批任务</h2><button class="soft" @click="load(scope)">刷新</button></div>
      <div class="tabs pad" aria-label="任务类型">
        <button v-if="!branch" :class="{on:kind === 'RESERVATION'}" @click="filterKind('RESERVATION')">预约审批</button>
        <button :class="{on:kind === 'MODIFY'}" @click="filterKind('MODIFY')">取车前改单</button>
        <button :class="{on:kind === 'EXTEND'}" @click="filterKind('EXTEND')">在租续租</button>
      </div>
      <div class="tabs pad">
        <button :class="{on:scope === 'PENDING'}" @click="load('PENDING')">待办</button>
        <button :class="{on:scope === 'DONE'}" @click="load('DONE')">已办与已结束</button>
      </div>
      <div class="box">
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-else-if="!result">正在加载审批任务…</p>
        <template v-else>
          <h3>{{ scope === 'PENDING' ? '等待审核' : '历史任务' }} · {{ result.total }}</h3>
          <p v-if="!result.items.length">当前没有任务。</p>
          <article v-for="task in result.items" :key="task.taskId" class="split">
            <div><strong>{{ task.orderNo }}</strong>　{{ kindLabels[kind] }}<span v-if="task.status"> · {{ statuses[task.status] }}</span>
              <p>提交于 {{ time(task.createdAt) }}<span v-if="task.validUntil && scope === 'PENDING'"> · 报价有效至 {{ time(task.validUntil) }}</span></p>
            </div>
            <button class="soft" @click="selected = task.orderId">{{ scope === 'PENDING' ? '处理任务' : '查看记录' }}</button>
          </article>
          <div v-if="result.total > 10" class="split">
            <button :disabled="page === 1" @click="load(scope,page-1)">上一页</button>
            第 {{ page }} 页
            <button :disabled="page*10 >= result.total" @click="load(scope,page+1)">下一页</button>
          </div>
        </template>
      </div>
    </template>
  </section>
</template>
