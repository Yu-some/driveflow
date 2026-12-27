<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSession } from '../../../stores/session'
import { ApiError } from '../../../api/client'
import { orderError, orderWriter, quote, type Quote } from '../../../api/order'
import QuoteDetails from '../../../components/QuoteDetails.vue'
import '../../../styles/orders.css'

const route = useRoute()
const router = useRouter()
const session = useSession()
function date(offset: number) {
  return new Date(Date.now() + 8 * 3600000 + offset * 86400000).toISOString().slice(0, 10)
}
const input = reactive({
  vehicleId: String(route.query.vehicleId || '101'),
  startDate: String(route.query.startDate || date(1)),
  endDate: String(route.query.endDate || date(8)),
})
const busy = ref(false)
const error = ref('')
const price = ref<Quote>()
const write = orderWriter()
watch(input, () => { price.value = undefined; error.value = '' })

async function submit() {
  if (busy.value || (price.value && session.user?.role !== 'USER')) return
  busy.value = true
  error.value = ''
  try {
    if (price.value) {
      const order = await write('/orders', { ...input, quoteFingerprint: price.value.quoteFingerprint })
      await router.push({ path: '/portal/orders', query: { id: order.id } })
    } else {
      price.value = await quote(input)
    }
  } catch (e) {
    if (e instanceof ApiError && e.code === 'PRICE_CHANGED') price.value = e.data as Quote
    error.value = orderError(e)
  } finally { busy.value = false }
}
</script>

<template>
  <section class="orders">
    <span class="kicker">天津中心店　/　预约用车</span>
    <h1>确认租期与费用</h1>
    <form class="panel" @submit.prevent="submit">
      <h2>选择租期</h2>
      <p>取车日计费，归还日不计费。试算期间不占用车辆。</p>
      <div class="fields">
        <label>车辆编号<input v-model="input.vehicleId" required pattern="[1-9][0-9]{0,17}" :disabled="busy"></label>
        <label>取车日期<input v-model="input.startDate" type="date" :min="date(0)" required :disabled="busy"></label>
        <label>归还日期<input v-model="input.endDate" type="date" :min="input.startDate" required :disabled="busy"></label>
        <button v-if="!price" class="primary" :disabled="busy">试算租金</button>
      </div>
      <p v-if="error" role="alert" class="notice">{{ error }}</p>
      <template v-if="price">
        <h2 class="entry">逐日费用</h2>
        <QuoteDetails :quote="price" :start="input.startDate" />
        <p v-if="session.user?.role === 'ADMIN'">管理员可试算费用，预约由租车用户本人提交。</p>
        <div v-else class="bar entry"><small>提交后由门店审核，可在我的订单查看进度。</small>
          <button class="primary" :disabled="busy">确认并提交预约</button>
        </div>
      </template>
    </form>
  </section>
</template>
