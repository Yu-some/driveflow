<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { request } from '../../../api/client'
import { labels, orderError, type Page, type Order } from '../../../api/order'
import OrderDetail from '../../../components/OrderDetail.vue'
import '../../../styles/orders.css'

const route = useRoute()
const status = ref('')
const number = ref('')
const selected = ref('')
const page = ref(1)
const data = ref<Page<Order>>()
const error = ref('')
let latest = 0

async function load(index = 1) {
  const token = ++latest
  page.value = index
  data.value = undefined
  error.value = selected.value = ''
  const params = new URLSearchParams({ page: String(index), size: '10' })
  if (status.value) params.set('status', status.value)
  if (number.value.trim()) params.set('orderNo', number.value.trim())
  try {
    const result = await request<Page<Order>>((route.meta.admin ? '/admin' : '') + '/orders?' + params)
    if (token === latest) data.value = result
  } catch (e) { if (token === latest) error.value = orderError(e) }
}
watch(() => route.fullPath, () => {
  status.value = number.value = ''
  void load()
  if (typeof route.query.id === 'string' && /^\d+$/.test(route.query.id)) selected.value = route.query.id
}, { immediate: true })
</script>

<template>
  <section class="orders">
    <div class="bar"><h1>{{ route.meta.admin ? '订单管理' : '我的订单' }}</h1>
      <RouterLink v-if="!route.meta.admin" to="/portal/book">预约用车</RouterLink>
      <RouterLink v-else to="/admin/tasks">审批待办</RouterLink>
    </div>
    <OrderDetail v-if="selected" :id="selected" :admin="!!route.meta.admin" @close="selected = ''" @updated="load()" />
    <div class="panel">
      <form class="fields" @submit.prevent="load()">
        <label>订单状态<select v-model="status">
          <option value="">全部状态</option>
          <option v-for="(label, key) in labels" :key="key" :value="key">{{ label }}</option>
        </select></label>
        <label>订单号<input v-model="number" placeholder="输入完整订单号" maxlength="32"></label>
        <button class="primary">查询</button>
      </form>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p v-else-if="!data">正在查询…</p>
      <template v-else>
        <p v-if="!data.items.length" class="entry">暂无符合条件的订单。</p>
        <article v-for="item in data.items" :key="item.id" class="entry bar">
          <div><strong>{{ item.model }}　</strong><span class="tag">{{ labels[item.status] }}</span>
            <p>{{ item.startDate }} 至 {{ item.endDate }}　¥{{ item.total }}</p>
            <small>{{ item.orderNo }}</small>
          </div>
          <button @click="selected = item.id">查看详情</button>
        </article>
        <div v-if="data.total > 10" class="bar entry">
          <button :disabled="page === 1" @click="load(page - 1)">上一页</button>
          第 {{ page }} 页 · 共 {{ data.total }} 条
          <button :disabled="page * 10 >= data.total" @click="load(page + 1)">下一页</button>
        </div>
      </template>
    </div>
  </section>
</template>
