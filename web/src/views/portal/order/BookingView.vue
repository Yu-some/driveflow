<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSession } from '../../../stores/session'
import { ApiError } from '../../../api/client'
import { orderError, orderWriter, quote, type Quote } from '../../../api/order'
import { today, plus, vehicle, calendar, type Vehicle, type Day } from '../../../api/vehicle'
import QuoteDetails from '../../../components/QuoteDetails.vue'
import CarPhoto from '../../../components/CarPhoto.vue'

const route = useRoute()
const router = useRouter()
const session = useSession()
const id = String(route.query.vehicleId || '101')
const start = ref(String(route.query.startDate || today()))
const end = ref(String(route.query.endDate || plus(today(),7)))
const car = ref<Vehicle>()
const days = ref<Day[]>([])
const price = ref<Quote>()
const busy = ref(false)
const error = ref('')
const write = orderWriter()
function back() {
  router.push({ path:'/portal/vehicles', query:{startDate:start.value,endDate:end.value,category:route.query.category} })
}
watch([start,end], () => { price.value = undefined; error.value = '' })
async function refresh() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  price.value = undefined
  try {
    car.value = await vehicle(id)
    price.value = await quote({ vehicleId:id, startDate:start.value, endDate:end.value })
    days.value = await calendar(id, start.value)
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
void refresh()
async function submit() {
  if (!price.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await write('/orders', { vehicleId:id, startDate:start.value, endDate:end.value,
      quoteFingerprint:price.value.quoteFingerprint })
    await router.push({ path:'/portal/orders', query:{id:result.id} })
  } catch (e) {
    if (e instanceof ApiError && e.code === 'PRICE_CHANGED') price.value = e.data as Quote
    error.value = orderError(e)
    if (e instanceof ApiError && e.code === 'VEHICLE_UNAVAILABLE') {
      days.value = await calendar(id,start.value).catch(() => [])
    }
  } finally { busy.value = false }
}
</script>

<template>
  <div class="wrap">
    <div class="split title"><h2>{{ car?.model || '车辆详情' }}</h2><button class="soft" @click="back">← 返回选车</button></div>
    <div class="two">
      <section v-if="car" class="box">
        <CarPhoto :model="car.model" />
        <div class="split">{{ car.brand }}　{{ car.category }}　{{ car.seats }} 座<strong>基础日租 ¥{{ Number(car.dailyPrice) }}</strong></div>
        <h3>可用日历</h3>
        <p class="sub">选中区间为蓝色，划线日期已占用。归还日不计费。</p>
        <div class="cal">
          <span v-for="day in days" :key="day.date" :class="{taken: !day.available,sel:day.available && day.date >= start && day.date < end}">
            {{ day.date.slice(5) }}
          </span>
        </div>
      </section>
      <form class="box" @submit.prevent="refresh">
        <h3>确认行程</h3>
        <div class="cols">
          <label>取车日期<input v-model="start" type="date" :min="today()" :disabled="busy" required></label>
          <label>还车日期<input v-model="end" type="date" :min="start" :disabled="busy" required></label>
        </div>
        <button class="soft full" :disabled="busy">更新日期与报价</button>
        <p v-if="error" role="alert" class="note warning">{{ error }}</p>
        <template v-if="price">
          <QuoteDetails :quote="price" :start="start" />
          <p class="note">取还车地点均为天津中心店。提前归还按原租金结算，超期按原基础日租补收。</p>
          <p v-if="session.user?.role === 'ADMIN'">管理员可试算费用，预约由租车用户本人提交。</p>
          <button v-else type="button" class="go full" :disabled="busy" @click="submit">预约这辆车</button>
        </template>
      </form>
    </div>
  </div>
</template>
