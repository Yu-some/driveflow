<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { tasks, type Task } from '../../../api/workflow'
import { orderError, type Page } from '../../../api/order'
import OrderDetail from '../../../components/OrderDetail.vue'

const selected = ref('')
const scope = ref('PENDING')
const page = ref(1)
const result = ref<Page<Task>>()
const error = ref('')
let latest = 0
async function load(tab: string, index = 1) {
  const token = ++latest
  selected.value = error.value = ''
  scope.value = tab
  page.value = index
  result.value = undefined
  try {
    const data = await tasks(tab, index)
    if (token === latest) result.value = data
  } catch (e) { if (token === latest) error.value = orderError(e) }
}
onMounted(() => load(scope.value))
</script>

<template>
  <section class="wrap">
    <OrderDetail v-if="selected" :id="selected" admin @close="selected = ''" @updated="load(scope)" />
    <template v-else>
      <div class="split title"><h2>预约审批</h2><button class="soft" @click="load(scope)">刷新</button></div>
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
            <div><strong>{{ task.orderNo }}</strong><p>提交于 {{ new Date(task.createdAt).toLocaleString('zh-CN') }}</p></div>
            <button class="soft" @click="selected = task.orderId">{{ scope === 'PENDING' ? '处理预约' : '查看轨迹' }}</button>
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
