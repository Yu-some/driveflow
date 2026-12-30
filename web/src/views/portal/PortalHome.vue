<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSession } from '../../stores/session'
import { fleet, today, plus, categories, energies, gearboxes, energyLabel, gearboxLabel, type Vehicle } from '../../api/vehicle'
import { orderError } from '../../api/order'
import { promotions, type PromotionCatalog } from '../../api/pricing'
import { addFavorite, listFavorites, memberError, removeFavorite } from '../../api/member'
import DriveIcon from '../../components/DriveIcon.vue'
import CarPhoto from '../../components/CarPhoto.vue'
import StoreMap from '../../components/StoreMap.vue'

import { useStores } from '../../api/stores'
const { stores, storeError } = useStores()
const cities = computed(() => [...new Set(stores.value.map(s => s.city))])
const pickup = ref('1')
const destination = ref('')
const route = useRoute()
const router = useRouter()
const home = computed(() => route.path === '/portal')
const slides = [
  ['随心租车','畅行无忧','立即租车','/portal/vehicles'],
  ['长租优惠','轻松出发','查看优惠','/portal/offers'],
  ['行程进度','全程可查','我的订单','/portal/orders'],
]
const pickupCity = computed(() => stores.value.find(s => String(s.id) === pickup.value)?.city || '')
const returnCity = computed(() => stores.value.find(s => String(s.id) === destination.value)?.city || '')
function chooseCity(city: string, returning = false) {
  const first = stores.value.find(s => s.city === city)
  if (returning) destination.value = first ? String(first.id) : ''
  else if (first) pickup.value = String(first.id)
}
const picks = ref<{car: Vehicle, store: string, name: string}[]>([])
const searching = ref(false)
const benefits = [
  ['shield','全程可追溯','订单状态实时跟踪'], ['tag','灵活计价','周末价 / 长租优惠'],
  ['bolt','快速审核','在线预约 · 高效处理'], ['support','贴心服务','取还车与费用指引'],
]
const slide = ref(0)
const start = ref(plus(today(), 1))
const end = ref(plus(start.value, 7))
const startTime = ref('10:00')
const endTime = ref('10:00')
const slots = Array.from({ length: 48 }, (_, i) => String(Math.floor(i / 2)).padStart(2, '0') + ':' + (i % 2 ? '30' : '00'))
const startAt = computed(() => `${start.value}T${startTime.value}:00+08:00`)
const endAt = computed(() => `${end.value}T${endTime.value}:00+08:00`)
const category = ref('')
const brand = ref('')
const model = ref('')
const minimum = ref(0)
const limit = ref(0)
const sort = ref(0)
const energy = ref('')
const gearbox = ref('')
const minSeats = ref(0)
const minLuggage = ref(0)
const saved = ref(false)
const session = useSession()
const canFavorite = computed(() => session.user?.role === 'USER')
const favorites = ref(new Set<string>())
const favLoading = ref(false)
const favError = ref('')
const favBusy = ref('')
async function loadFavorites() {
  favError.value = ''
  if (!canFavorite.value) { favorites.value = new Set(); return }
  favLoading.value = true
  try {
    const items = await listFavorites()
    favorites.value = new Set(items.map(item => String(item.vehicleId)))
  } catch (e) { favError.value = memberError(e) }
  finally { favLoading.value = false }
}
async function favorite(id: string) {
  if (!canFavorite.value || favBusy.value) return
  favBusy.value = id
  favError.value = ''
  const had = favorites.value.has(id)
  try {
    if (had) await removeFavorite(id)
    else await addFavorite(id)
    const next = new Set(favorites.value)
    if (had) next.delete(id)
    else next.add(id)
    favorites.value = next
    if (saved.value) void loadFleet()
  } catch (e) { favError.value = memberError(e) }
  finally { favBusy.value = '' }
}
const cars = ref<Vehicle[]>([])
const page = ref(1)
const total = ref(0)
const pageSize = 12
let fleetRevision = 0
const loading = ref(false)
const error = ref('')
const promoCatalog = ref<PromotionCatalog>({ packages: [], coupons: [] })
const compared = ref<Vehicle[]>([])
const compareNotice = ref('')
const isCompared = (id: string) => compared.value.some(car => car.id === id)
function toggleCompare(car: Vehicle) {
  compareNotice.value = ''
  if (isCompared(car.id)) { compared.value = compared.value.filter(item => item.id !== car.id); return }
  if (compared.value.length >= 3) { compareNotice.value = '最多同时对比 3 辆车，请先移除一辆。'; return }
  compared.value = [...compared.value, car]
}
const foldText = (rate: number) => (rate * 10).toFixed(1).replace(/\.0$/, '')
const sorting = ['DEFAULT', 'DAILY_ASC', 'DAILY_DESC', 'TOTAL_ASC', 'TOTAL_DESC']
function clear() {
  category.value = brand.value = model.value = energy.value = gearbox.value = ''
  sort.value = minimum.value = limit.value = minSeats.value = minLuggage.value = 0
  saved.value = false
}
watch([home, stores, pickup, destination, startAt, endAt, category], async (_, __, cleanup) => {
  let active = true
  cleanup(() => { active = false })
  picks.value = []
  searching.value = false
  if (!home.value || !pickupCity.value || !start.value || !end.value || endAt.value <= startAt.value) return
  const nearby = stores.value.filter(s => s.city === pickupCity.value)
    .sort((a,b) => Number(String(b.id) === pickup.value) - Number(String(a.id) === pickup.value))
  searching.value = true
  const pages = await Promise.allSettled(nearby.map(async s => {
    const store = String(s.id)
    const page = await fleet({ pickupStoreId:store, returnStoreId:destination.value || store,
      startAt:startAt.value, endAt:endAt.value, category:category.value || undefined, size:12, page:1 })
    return page.items.map(car => ({car,store,name:s.name}))
  }))
  if (!active) return
  searching.value = false
  const unique = new Set<string>()
  for (const page of pages) {
    if (page.status !== 'fulfilled') continue
    for (const item of page.value) {
      if (unique.has(item.car.model)) continue
      unique.add(item.car.model)
      picks.value.push(item)
      if (picks.value.length === 4) return
    }
  }
  if (pages.every(p => p.status === 'rejected')) error.value = '查询失败，请检查门店营业时间或稍后重试。'
}, { immediate:true })
const filters = [start, end, startTime, endTime, pickup, destination, brand, model, category,
  minimum, limit, sort, energy, gearbox, minSeats, minLuggage, saved]
watch(filters, () => { page.value = 1 }, { flush: 'sync' })
watch([start, end, startTime, endTime, pickup, destination], () => { compared.value = []; compareNotice.value = '' })
watch(() => route.fullPath, () => {
  clear()
  pickup.value = String(route.query.pickupStoreId || '1')
  destination.value = String(route.query.returnStoreId || '')
  const timedStart = String(route.query.startAt || '')
  const timedEnd = String(route.query.endAt || '')
  if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(timedStart) && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(timedEnd)) {
    start.value = timedStart.slice(0, 10)
    end.value = timedEnd.slice(0, 10)
    startTime.value = timedStart.slice(11, 16)
    endTime.value = timedEnd.slice(11, 16)
  } else {
    start.value = plus(today(), 1)
    end.value = plus(start.value, 7)
    startTime.value = endTime.value = '10:00'
  }
  category.value = String(route.query.category || '')
  brand.value = String(route.query.brand || '')
  model.value = String(route.query.model || '')
  energy.value = String(route.query.energy || '')
  gearbox.value = String(route.query.gearbox || '')
  minimum.value = Number(route.query.minPrice) || 0
  limit.value = Number(route.query.maxPrice) || 0
  minSeats.value = Number(route.query.minSeats) || 0
  minLuggage.value = Number(route.query.minLuggage) || 0
  sort.value = Math.max(0, sorting.indexOf(String(route.query.sort)))
  saved.value = route.query.saved === '1'
  page.value = Math.max(1, Math.floor(Number(route.query.page) || 1))
}, { immediate:true })
async function loadFleet() {
  const revision = ++fleetRevision
  error.value = ''
  loading.value = !home.value
  if (home.value) return
  if (!start.value || !end.value || endAt.value <= startAt.value) {
    loading.value = false
    cars.value = []
    total.value = 0
    error.value = '请选择有效的取还时刻，还车须晚于取车。'
    return
  }
  try {
    const base = {
      pickupStoreId: pickup.value, returnStoreId: destination.value || pickup.value,
      energy: energy.value || undefined, gearbox: gearbox.value || undefined,
      minSeats: minSeats.value || undefined, minLuggage: minLuggage.value || undefined,
      brand: brand.value || undefined, model: model.value || undefined, category: category.value || undefined,
      minPrice: minimum.value || undefined, maxPrice: limit.value || undefined,
      favoritesOnly: saved.value || undefined, sort: sorting[sort.value], page: page.value,
      size: pageSize,
    }
    const data = await fleet({ ...base, startAt: startAt.value, endAt: endAt.value })
    if (revision !== fleetRevision) return
    if (page.value > 1 && !data.items.length && !home.value) {
      page.value = Math.max(1, Math.ceil(data.total / pageSize))
      return
    }
    cars.value = data.items
    total.value = data.total
  }
  catch (ex) { if (revision === fleetRevision) error.value = orderError(ex) }
  finally { if (revision === fleetRevision) loading.value = false }
}
watch([...filters, page, home], loadFleet, { immediate: true })
function open(id?: string, store = pickup.value) {
  if (!start.value || !end.value || loading.value) return
  if (endAt.value <= startAt.value) { error.value = '还车时刻必须晚于取车时刻。'; return }
  const query = { vehicleId:id, pickupStoreId:store, returnStoreId:destination.value || undefined, startAt:startAt.value, endAt:endAt.value, category:category.value || undefined }
  router.push({ path: id ? '/portal/book' : '/portal/vehicles', query: {
    ...query, brand: brand.value || undefined, model: model.value || undefined, sort: sorting[sort.value],
    energy: energy.value || undefined, gearbox: gearbox.value || undefined, minPrice: minimum.value || undefined,
    maxPrice: limit.value || undefined, minSeats: minSeats.value || undefined, minLuggage: minLuggage.value || undefined,
    saved: saved.value ? '1' : undefined, page: page.value > 1 ? page.value : undefined,
  } })
}
watch(home, isHome => {
  if (isHome) return
  void loadFavorites()
  promotions().then(data => { promoCatalog.value = data }).catch(() => { promoCatalog.value = { packages: [], coupons: [] } })
}, { immediate: true })
</script>
<template>
  <section v-if="home" class="hero">
    <div class="wrap">
      <h1>{{ slides[slide][0] }} · <em>{{ slides[slide][1] }}</em></h1>
      <div class="checks"><span v-for="s in ['车型丰富','价格透明','安全可靠','全程可追溯']" :key="s"><DriveIcon name="check" />{{ s }}</span></div>
      <button class="go rent" @click="slide ? router.push(slides[slide][3]) : open()">{{ slides[slide][2] }}<DriveIcon name="arrow" /></button>
      <div class="pager"><button v-for="(s,i) in slides" :key="i" :aria-pressed="slide === i" :aria-label="s[0]" @click="slide = i" /></div>
    </div>
  </section>
  <div class="wrap">
    <div v-if="!home" class="title split"><h2>车辆租赁</h2><button class="soft" @click="router.push('/portal')">返回首页</button></div>
    <form class="searchbar" @submit.prevent="open()">
      <div class="location">
        <label>取车城市<select :value="pickupCity" @change="chooseCity(($event.target as HTMLSelectElement).value)">
          <option v-for="city in cities" :key="city">{{ city }}</option>
        </select></label>
        <label>取车门店<select v-model="pickup" required>
          <option v-for="s in stores.filter(x => x.city === pickupCity)" :key="s.id" :value="String(s.id)">{{ s.name }}</option>
        </select></label>
      </div>
      <div class="location">
        <label>还车城市<select :value="returnCity" @change="chooseCity(($event.target as HTMLSelectElement).value,true)">
          <option value="">原店</option><option v-for="city in cities" :key="city">{{ city }}</option>
        </select></label>
        <label>还车门店<select v-model="destination">
          <option value="">原店归还</option>
          <option v-for="s in stores.filter(x => x.city === returnCity)" :key="s.id" :value="String(s.id)">{{ s.name }}</option>
        </select></label>
      </div>
      <label>取车日期与时刻（北京时间）
        <span class="date-time">
          <input v-model="start" type="date" :min="today()" required>
          <select v-model="startTime" aria-label="取车时刻"><option v-for="s in slots" :key="s" :value="s">{{ s }}</option></select>
        </span>
      </label>
      <label>还车日期与时刻（北京时间）
        <span class="date-time">
          <input v-model="end" type="date" :min="start || today()" required>
          <select v-model="endTime" aria-label="还车时刻"><option v-for="s in slots" :key="s" :value="s">{{ s }}</option></select>
        </span>
      </label>
      <label>车型<select v-model="category"><option v-for="(c,i) in categories" :key="c" :value="i ? c : ''">{{ c }}</option></select></label>
      <button class="go searchbtn" :disabled="loading"><DriveIcon name="search" />查询车辆</button>
    </form>
    <p v-if="home && error" class="note warning" role="alert">{{ error }}</p>
    <p v-if="storeError" role="alert">{{ storeError }}</p>
    <StoreMap v-if="!home" :stores="stores" :pickup="pickup" :destination="destination"
      :start-at="startAt" :end-at="endAt"
      @update:pickup="pickup = $event" @update:destination="destination = $event" />
    <p v-if="!home && promoCatalog.packages.length" class="note promo-line">可选套餐：
      <span v-for="p in promoCatalog.packages" :key="p.code" class="tag">{{ p.name }} · 满 {{ p.minDays }} 个完整日，长租折扣后租金再 {{ foldText(p.discountRate) }} 折</span>
      <span class="sub">套餐折扣在长租优惠之后、优惠券之前叠加，逐项列入报价。</span>
    </p>
    <div v-if="home" class="benefits">
      <div v-for="[icon,title,description] in benefits" :key="icon" class="service">
        <span class="glyph"><DriveIcon :name="icon" /></span>
        <div><b>{{ title }}</b><small>{{ description }}</small></div>
      </div>
    </div>
    <section v-if="home" class="popular">
      <div class="row cities"><h3>热门租车城市</h3>
        <button v-for="city in cities" :key="city" :class="{on:city === pickupCity}" :aria-pressed="city === pickupCity"
          @click="chooseCity(city)">{{ city }}</button>
      </div>
      <div class="split"><h2>热门车型推荐</h2><button class="soft" @click="open()">查看所选门店全部车辆 ›</button></div>
      <p class="sub">{{ pickupCity }} · 所选时段可租，优先展示取车门店的车型</p>
      <p v-if="searching" role="status">正在查询车辆…</p>
      <p v-else-if="!picks.length && !error">暂无可租车辆，请调整城市、车型或取还时间。</p>
      <div v-else class="fleet">
        <article v-for="{car,store,name} in picks" :key="car.id" class="vehicle">
          <CarPhoto :model="car.model" :image-id="car.imageIds[0]" card @click="open(car.id,store)" />
          <h3>{{ car.brand }} · {{ car.model }}</h3>
          <p>{{ car.category }} · {{ car.seats }} 座 · {{ energyLabel(car.energy) }}</p>
          <p class="sub">{{ name }} · 同车型可租 {{ car.sameModelCount ?? 1 }} 辆</p>
          <div class="split"><span><b class="price">¥{{ Number(car.dailyPrice) }}</b> / 天</span>
            <button class="go" @click="open(car.id,store)">查看详情</button></div>
        </article>
      </div>
    </section>
    <div v-else class="more">
      <label>品牌<input v-model.lazy.trim="brand" maxlength="60" placeholder="全部品牌"></label>
      <label>车型名称<input v-model.lazy.trim="model" maxlength="60" placeholder="输入车型关键词"></label>
      <label>能源<select v-model="energy"><option value="">不限</option><option v-for="[code,label] in energies" :key="code" :value="code">{{ label }}</option></select></label>
      <label>挡位<select v-model="gearbox"><option value="">不限</option><option v-for="[code,label] in gearboxes" :key="code" :value="code">{{ label }}</option></select></label>
      <label>座位<select v-model.number="minSeats"><option :value="0">不限</option><option :value="5">5 座及以上</option><option :value="7">7 座及以上</option></select></label>
      <label>行李空间<select v-model.number="minLuggage"><option :value="0">不限</option><option :value="300">300 L 以上</option><option :value="500">500 L 以上</option></select></label>
      <label>基础日租上限<select v-model.number="limit"><option :value="0">不限</option><option v-for="n in [200,300,400]" :key="n" :value="n">¥{{ n }}</option></select></label>
      <label>基础日租下限<input v-model.lazy.number="minimum" type="number" min="0" step="1"></label>
      <button v-if="canFavorite" :class="saved ? 'on' : 'line'" @click="saved = !saved">仅看收藏</button><button class="soft" @click="clear">清除筛选</button>
    </div>
    <div v-if="!home" class="layout">
      <aside class="side">
        <button v-for="(c,i) in categories" :key="c" class="category" :class="{on: category === (i ? c : '')}" @click="category = i ? c : ''">
          <DriveIcon :name="['grid','car','car','car','van','bolt'][i]" />{{ c }}
        </button>
      </aside>
      <section>
        <div class="fleet-head"><h2>可租车辆 · {{ total }}</h2>
          <div class="sort"><button v-for="(s,i) in ['综合排序','日租从低到高','日租从高到低','预计总价从低到高','预计总价从高到低']" :key="s" :class="{active:sort === i}" @click="sort = i">{{ s }}</button></div>
        </div>
        <p v-if="error" role="alert" class="note warning">{{ error }}</p>
        <p v-if="favError" role="alert" class="note warning">{{ favError }}</p>
        <p v-if="loading || favLoading" class="box empty">正在查询车辆…</p>
        <div v-else-if="!error && !cars.length" class="box empty">暂无可租车辆，请调整日期或筛选条件。<button class="soft" @click="clear">清除筛选</button></div>
        <div v-else-if="!error" class="fleet">
          <article v-for="car in cars" :key="car.id" class="vehicle">
            <CarPhoto :model="car.model" :image-id="car.imageIds[0]" card @click="open(car.id)" />
            <div class="split"><h3>{{ car.brand }} · {{ car.model }}</h3>
              <button v-if="canFavorite" class="heart" :aria-pressed="favorites.has(car.id)" :aria-label="'收藏' + car.model"
                :disabled="favBusy === car.id" @click="favorite(car.id)"><DriveIcon name="heart" /></button>
            </div>
            <p>{{ car.category }} · {{ car.seats }}座 · {{ energyLabel(car.energy) }} · {{ gearboxLabel(car.gearbox) }} · 行李 {{ car.luggageL || '—' }} L</p>
            <div><span class="price">¥{{ Number(car.dailyPrice) }}</span><small> / 天</small></div>
            <p v-if="car.totalPrice" class="sub">该行程预计总价 ¥{{ car.totalPrice }}（含基础保障）</p>
            <p v-if="car.sameModelCount" class="sub">同车型可租 {{ car.sameModelCount }} 辆</p>
            <div class="row">
              <button class="go" @click="open(car.id)">查看详情</button>
              <button :class="isCompared(car.id) ? 'on' : 'line'" @click="toggleCompare(car)">{{ isCompared(car.id) ? '已加入对比' : '加入对比' }}</button>
            </div>
          </article>
        </div>
        <div v-if="!home && !loading && !error && total > pageSize" class="split pad">
          <button class="soft" :disabled="page === 1" @click="page--">上一页</button>
          <span>第 {{ page }} / {{ Math.ceil(total / pageSize) }} 页</span>
          <button class="soft" :disabled="page * pageSize >= total" @click="page++">下一页</button>
        </div>
      </section>
    </div>
    <section v-if="!home && compared.length" class="box compare">
      <div class="split"><h3>车辆对比（{{ compared.length }}/3）</h3><button class="soft" @click="compared = []; compareNotice = ''">清空对比</button></div>
      <p v-if="compareNotice" class="note warning" role="status">{{ compareNotice }}</p>
      <table>
        <thead><tr><th>项目</th><th v-for="car in compared" :key="car.id">{{ car.model }}</th></tr></thead>
        <tbody>
          <tr><td>基础日租</td><td v-for="car in compared" :key="car.id">¥{{ Number(car.dailyPrice) }}</td></tr>
          <tr><td>整段预计总价</td><td v-for="car in compared" :key="car.id">{{ car.totalPrice ? '¥' + car.totalPrice : '—' }}</td></tr>
          <tr><td>能源 / 挡位</td><td v-for="car in compared" :key="car.id">{{ energyLabel(car.energy) }} / {{ gearboxLabel(car.gearbox) }}</td></tr>
          <tr><td>座位</td><td v-for="car in compared" :key="car.id">{{ car.seats }} 座</td></tr>
          <tr><td>行李空间</td><td v-for="car in compared" :key="car.id">{{ car.luggageL || '—' }} L</td></tr>
          <tr><td>同车型可租</td><td v-for="car in compared" :key="car.id">{{ car.sameModelCount ?? '—' }} 辆</td></tr>
          <tr><td>操作</td><td v-for="car in compared" :key="car.id"><button class="soft" @click="toggleCompare(car)">移除</button> <button class="go" @click="open(car.id)">选它</button></td></tr>
        </tbody>
      </table>
      <p class="note">预计总价按当前筛选的取还时间、取还门店与基础保障计算；最终以确认页所选保障方案为准。</p>
    </section>
  </div>
</template>
<style scoped>
.searchbar > *, .date-time input { min-width:0 }
@media(min-width:1240px) {
  .searchbar { grid-template-columns:repeat(2,minmax(206px,1fr)) repeat(2,minmax(220px,1fr)) minmax(102px,.7fr) 120px; gap:clamp(10px,1vw,20px); padding-block:22px }
}
@media(min-width:761px) and (max-width:1239px) {
  .searchbar { grid-template-columns:repeat(3,minmax(0,1fr)); gap:12px }
  .searchbar input,.searchbar select { padding-inline:5px }
}
@media(max-width:760px) {
  .searchbar { grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px }
  .searchbar label:has(.date-time) { grid-column:1/-1 }
}
.promo-line .tag { margin: 0 6px 4px 0; }
.compare table { width: 100%; border-collapse: collapse; margin-top: 8px; }
.compare th, .compare td { padding: 6px 8px; text-align: left; border-bottom: 1px solid #eef2f7; }
.date-time { display: flex; gap: 4px; align-items: center; }
.date-time input { flex:1; width:100% }
.date-time select { flex:0 0 82px; min-width:0 }
.hero { flex:1 0 auto; min-height:clamp(250px,20vw,320px) }
.hero + .wrap { flex:none; margin-block:0 }
@media(min-width:801px) {
  .hero { display:flex; align-items:stretch; min-height:max(265px,22vw) }
  .hero .wrap { height:auto; margin-block:0; display:flex; flex-direction:column; align-items:flex-start; justify-content:center; padding-block:20px 72px }
  .hero:before { background-size:cover; background-position:72% 94%; background-repeat:no-repeat }
  .hero:after { background:linear-gradient(90deg,#e5f2ff 22%,#e5f2ffed 31%,transparent 60%),linear-gradient(0deg,#f5f8fe,transparent 19%) }
  .pager { bottom:55px }
  .benefits { margin:clamp(14px,2.6vh,30px) 0; padding-block:clamp(12px,2.2vh,28px) }
}
@media(max-width:800px) {
  .hero { min-height:clamp(250px,60vw,320px) }
}

.location { display:grid; grid-template-columns:minmax(72px,1fr) minmax(115px,1.65fr); gap:5px }
.location select { padding-inline:5px }
.popular { padding-bottom:24px }
.popular h2 { font-size:21px }
.popular .fleet { margin-top:14px }
.cities { background:white; padding:12px 16px; border-radius:14px; gap:6px; margin-bottom:20px }
.cities h3 { font-size:16px; margin-right:10px }
.cities button { font-size:14px; padding:6px 13px }
@media(max-width:760px){ .location { grid-column:1/-1 } .cities button { padding:5px 8px } }
</style>
