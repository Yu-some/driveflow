<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSession } from '../../../stores/session'
import { ApiError } from '../../../api/client'
import { orderError, orderWriter, quote, type Page, type Quote } from '../../../api/order'
import { bookingOffers, promotions, type Plan, type RentalPackage } from '../../../api/pricing'
import { today, plus, vehicle, calendar, timedCalendar, type Vehicle, type Day } from '../../../api/vehicle'
import { getPoints, listMyCoupons, memberError, vehicleReviews, type MemberReview, type UserCoupon } from '../../../api/member'
import { getDriverLicense, licenseError as licenseErrorText, type DriverLicense } from '../../../api/license'
import QuoteDetails from '../../../components/QuoteDetails.vue'
import CarPhoto from '../../../components/CarPhoto.vue'
import DriveIcon from '../../../components/DriveIcon.vue'

import { useStores } from '../../../api/stores'
const { name } = useStores()
const route = useRoute()
const trip = { pickupStoreId: Number(route.query.pickupStoreId) || undefined,
  returnStoreId: Number(route.query.returnStoreId) || undefined }
const router = useRouter()
const session = useSession()
const id = String(route.query.vehicleId || '101')
const queryStartAt = String(route.query.startAt || '')
const queryEndAt = String(route.query.endAt || '')
const hasQueryTimes = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(queryStartAt) && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(queryEndAt)
const start = ref(hasQueryTimes ? queryStartAt.slice(0, 10) : String(route.query.startDate || today()))
const end = ref(hasQueryTimes ? queryEndAt.slice(0, 10) : String(route.query.endDate || plus(today(),7)))
// 日租沿用自然日；分时按北京时间半小时一档选择起止时刻（带 +08:00 偏移提交）。
const mode = ref<'DAY'|'TIME'>(hasQueryTimes ? 'TIME' : 'DAY')
const startTime = ref(hasQueryTimes ? queryStartAt.slice(11, 16) : '10:00')
const endTime = ref(hasQueryTimes ? queryEndAt.slice(11, 16) : '15:00')
const slots = Array.from({ length: 48 }, (_, i) => String(Math.floor(i / 2)).padStart(2, '0') + ':' + (i % 2 ? '30' : '00'))
const startAt = computed(() => `${start.value}T${startTime.value}:00+08:00`)
const endAt = computed(() => `${end.value}T${endTime.value}:00+08:00`)
const car = ref<Vehicle>()
const selectedPhoto = ref(0)
const days = ref<Day[]>([])
const timeAvailable = ref<boolean>()
const plans = ref<Plan[]>([])
const packages = ref<RentalPackage[]>([])
const protectionPlanId = ref<number>()
const packageCode = ref('')
const optionsLoading = ref(true)
const optionError = ref('')
const couponCode = ref('')
const coupons = ref<UserCoupon[]>([])
const couponError = ref('')
const pointsBalance = ref(0)
const pointsError = ref('')
const usePoints = ref(false)
const price = ref<Quote>()
const busy = ref(false)
const error = ref('')
const licenseData = ref<DriverLicense>()
const licenseLoading = ref(true)
const licenseLoadError = ref('')
const write = orderWriter()
const reviewPage = ref(1)
const reviewData = ref<Page<MemberReview>>()
const reviewLoading = ref(false)
const reviewError = ref('')
const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
})
const selectedPlan = computed(() => plans.value.find(plan => plan.id === protectionPlanId.value))
const fullDays = computed(() => Math.max(0, Math.floor((mode.value === 'TIME'
  ? Date.parse(endAt.value) - Date.parse(startAt.value)
  : Date.parse(end.value) - Date.parse(start.value)) / 86400000)))
const selectedPackage = computed(() => packages.value.find(item => item.code === packageCode.value))
const packageIneligible = computed(() => !!selectedPackage.value && fullDays.value < selectedPackage.value.minDays)
const licenseStatusText: Record<string, string> = {
  MISSING: '未提交', PENDING_REVIEW: '审核中', REJECTED: '已驳回', EXPIRED: '已过期', VERIFIED: '已认证',
}
const licenseNotice = computed(() => {
  if (session.user?.role !== 'USER') return null
  if (licenseLoading.value) {
    return { tone: '', status: '检查中', title: '正在检查驾驶资格…', detail: '', action: '', actionLabel: '' }
  }
  if (licenseLoadError.value || !licenseData.value) {
    return { tone: 'warn', status: '加载失败', title: '驾驶资格状态暂时无法加载', detail: licenseLoadError.value || '请重试，或先到个人资料页查看认证状态。', action: 'retry', actionLabel: '重试' }
  }
  const data = licenseData.value
  const status = licenseStatusText[data.status] || data.status
  const base = { tone: 'warn', status, action: 'certify', actionLabel: '去认证' }
  if (data.status === 'PENDING_REVIEW') {
    return { ...base, title: '驾驶资格正在审核中', detail: '资料已提交，等待总部审核；审核通过后才能提交预约。', actionLabel: '查看审核状态' }
  }
  if (data.status === 'REJECTED' || (!data.license && data.latestSubmission?.status === 'REJECTED')) {
    const reason = data.latestSubmission?.rejectReason
    return { ...base, status: '已驳回', title: '驾驶资格审核未通过', detail: reason ? `驳回原因：${reason}。请修改资料后重新提交认证。` : '请修改资料后重新提交认证。', actionLabel: '重新提交认证' }
  }
  const licensed = data.license
  if (!licensed) {
    return { ...base, status: data.status === 'EXPIRED' ? '已过期' : '未提交', title: data.status === 'EXPIRED' ? '驾驶证已过期' : '尚未完成驾驶资格认证', detail: data.status === 'EXPIRED' ? '请重新提交资料并等待审核。' : '请先提交驾驶证资料并通过审核，再预约车辆。', actionLabel: data.status === 'EXPIRED' ? '重新认证' : '去认证' }
  }
  if (licensed.validUntil < end.value) {
    const expired = licensed.validUntil < today()
    return { ...base, status: expired ? '已过期' : status, title: expired ? '驾驶证已过期' : '驾驶资格不能覆盖本次租期', detail: `驾驶证有效期至 ${licensed.validUntil}，本次租期需至 ${end.value}；请更新认证或调整还车日期。`, actionLabel: '更新认证' }
  }
  if (licensed.validFrom > start.value) {
    return { ...base, status, title: '驾驶证尚未生效', detail: `驾驶证生效日为 ${licensed.validFrom}，晚于本次取车日 ${start.value}；请调整行程或更新认证。`, actionLabel: '更新认证' }
  }
  if (car.value?.gearbox === 'MANUAL' && licensed.licenseClass === 'C2') {
    return { ...base, title: '准驾车型不符', detail: '所选车辆为手动挡，需要 C1 驾驶证；当前为 C2，请更换自动挡车辆或更新认证。', actionLabel: '更新认证' }
  }
  return { tone: 'ok', status: '已认证', title: '驾驶资格已认证', detail: `${licensed.licenseClass} 驾驶证有效期 ${licensed.validFrom} 至 ${licensed.validUntil}，覆盖本次租期。`, action: 'certify', actionLabel: '查看认证' }
})
function payload() {
  const selection = { ...trip, vehicleId: id, couponCode: couponCode.value || undefined,
    protectionPlanId: protectionPlanId.value, packageCode: packageCode.value || undefined,
    usePoints: usePoints.value }
  return mode.value === 'TIME'
    ? { ...selection, startAt:startAt.value, endAt:endAt.value }
    : { ...selection, startDate:start.value, endDate:end.value }
}
const confirming = computed(() => route.query.step === 'confirm')
function changeStep(confirm: boolean) {
  router.push({ path:route.path, query:{ ...router.resolve(currentBookingPath()).query, step: confirm ? 'confirm' : undefined } })
}
function back() {
  if (confirming.value) return changeStep(false)
  const dates = mode.value === 'TIME' ? { startAt: startAt.value, endAt: endAt.value }
    : { startDate: start.value, endDate: end.value }
  const filters = { ...route.query }
  for (const key of ['vehicleId', 'step', 'startAt', 'endAt', 'startDate', 'endDate']) delete filters[key]
  router.push({ path:'/portal/vehicles', query:{...filters,...trip,...dates} })
}
function currentBookingPath() {
  const query: import('vue-router').LocationQueryRaw = { ...route.query, vehicleId: id }
  for (const key of ['startAt','endAt','startDate','endDate']) delete query[key]
  if (trip.pickupStoreId !== undefined) query.pickupStoreId = String(trip.pickupStoreId)
  if (trip.returnStoreId !== undefined) query.returnStoreId = String(trip.returnStoreId)
  if (mode.value === 'TIME') {
    query.startAt = startAt.value
    query.endAt = endAt.value
  } else {
    query.startDate = start.value
    query.endDate = end.value
  }
  return router.resolve({ path: route.path, query: {...query, step: confirming.value ? 'confirm' : undefined} }).fullPath
}
function openLicense() {
  const query: Record<string, string> = { return: currentBookingPath() }
  if (licenseNotice.value?.actionLabel === '更新认证') query.licenseUpdate = '1'
  router.push({ path: '/portal/profile', query })
}
async function loadLicense() {
  if (session.user?.role !== 'USER') {
    licenseData.value = undefined
    licenseLoading.value = false
    licenseLoadError.value = ''
    return
  }
  licenseLoading.value = true
  licenseLoadError.value = ''
  try {
    licenseData.value = await getDriverLicense()
  } catch (e) {
    licenseLoadError.value = licenseErrorText(e)
  } finally {
    licenseLoading.value = false
  }
}
watch([start, end, startTime, endTime, mode], () => {
  price.value = undefined
  timeAvailable.value = undefined
  days.value = []
  error.value = ''
})
watch([couponCode, protectionPlanId, packageCode, usePoints], () => { price.value = undefined; error.value = '' })
watch(() => session.user?.id, async (userId, _, cleanup) => {
  coupons.value = []
  couponCode.value = ''
  couponError.value = ''
  pointsBalance.value = 0
  pointsError.value = ''
  usePoints.value = false
  if (!userId || session.user?.role !== 'USER') return
  let current = true
  cleanup(() => { current = false })
  const [couponResult, pointsResult] = await Promise.allSettled([listMyCoupons(), getPoints()])
  if (!current) return
  if (couponResult.status === 'fulfilled') coupons.value = couponResult.value.filter(c => c.eligibleNow)
  else couponError.value = memberError(couponResult.reason)
  if (pointsResult.status === 'fulfilled') pointsBalance.value = pointsResult.value.total
  else pointsError.value = '会员积分暂时无法加载，仍可继续预订。'
}, { immediate: true })
watch(() => session.user?.id, () => { void loadLicense() }, { immediate: true })
async function refresh() {
  if (busy.value || optionsLoading.value || packageIneligible.value) return
  busy.value = true
  error.value = ''
  price.value = undefined
  try {
    car.value = await vehicle(id)
    if (mode.value === 'TIME') {
      timeAvailable.value = (await timedCalendar(id, startAt.value, endAt.value, trip)).available
      if (!timeAvailable.value) {
        error.value = '该时段不可预约，请更换时刻或车辆。'
        return
      }
    } else {
      days.value = await calendar(id, start.value, trip)
    }
    price.value = await quote(payload())
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
async function loadOptions() {
  optionsLoading.value = true
  optionError.value = ''
  const [coverage, tariff] = await Promise.allSettled([bookingOffers(), promotions()])
  if (coverage.status === 'fulfilled') {
    plans.value = coverage.value.protectionPlans
    protectionPlanId.value = plans.value.find(plan => plan.code === 'BASIC')?.id
  }
  if (tariff.status === 'fulfilled') packages.value = tariff.value.packages
  if (coverage.status === 'rejected' || tariff.status === 'rejected') optionError.value = '部分保障或套餐选项暂时无法加载。'
  optionsLoading.value = false
  await refresh()
}
void loadOptions()
async function loadReviews(page = 1) {
  reviewLoading.value = true
  reviewError.value = ''
  try {
    reviewData.value = await vehicleReviews(id, page, 5)
    reviewPage.value = page
  } catch (e) { reviewError.value = memberError(e) }
  finally { reviewLoading.value = false }
}
void loadReviews()
async function submit() {
  if (!price.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await write('/orders', { ...payload(), quoteFingerprint:price.value.quoteFingerprint })
    await router.replace({ path:'/portal/orders', query:{id:result.id, view:'submitted'} })
  } catch (e) {
    if (e instanceof ApiError && e.code === 'PRICE_CHANGED') price.value = e.data as Quote
    error.value = orderError(e)
    if (e instanceof ApiError && e.code.startsWith('COUPON_')) price.value = undefined
    if (e instanceof ApiError && e.code.startsWith('POINTS_')) price.value = undefined
    if (e instanceof ApiError && (e.code.startsWith('LICENSE_') || e.code === 'RENEWAL_LICENSE_REQUIRED')) {
      await loadLicense()
    }
    if (e instanceof ApiError && e.code === 'VEHICLE_UNAVAILABLE') {
      price.value = undefined
      if (mode.value === 'TIME') timeAvailable.value = false
      else days.value = await calendar(id, start.value, trip).catch(() => [])
    }
  } finally { busy.value = false }
}
</script>

<template>
  <div class="wrap">
    <div class="split title"><h2>{{ confirming ? '确认订单' : car?.model || '车辆详情' }}</h2><button class="soft" @click="back">← {{ confirming ? '返回车辆详情' : '返回选车' }}</button></div>
    <div class="two" :class="{ checkout: confirming }">
      <section v-if="car" class="box">
        <h3 v-if="confirming">{{ car.model }}</h3>
        <CarPhoto :model="car.model" :image-id="car.imageIds[selectedPhoto]" />
        <div v-if="!confirming && car.imageIds.length > 1" class="row pad" aria-label="车辆照片">
          <button v-for="(photo, index) in car.imageIds" :key="photo" type="button" class="soft"
            :aria-pressed="selectedPhoto === index" @click="selectedPhoto = index">照片 {{ index + 1 }}</button>
        </div>
        <div class="split">{{ car.brand }}　{{ car.category }}　{{ car.seats }} 座<strong>基础日租 ¥{{ Number(car.dailyPrice) }}</strong></div>
        <template v-if="!confirming">
        <h3>可用日历</h3>
        <div v-if="mode === 'TIME'" class="cal" aria-live="polite">
          <p v-if="timeAvailable === undefined" class="sub">更新行程可查询所选时段的库存。</p>
          <span v-else :class="{ taken: !timeAvailable, sel: timeAvailable }">
            {{ start }} {{ startTime }} 至 {{ end }} {{ endTime }} · {{ timeAvailable ? '可租' : '不可租' }}
          </span>
        </div>
        <div v-else class="cal">
          <span v-for="day in days" :key="day.date" :class="{taken: !day.available,sel:day.available && day.date >= start && day.date < end}">
            {{ day.date.slice(5) }}
          </span>
        </div>
        </template>
        <p v-else class="note">{{ name(trip.pickupStoreId || 1) }} 取车 → {{ name(trip.returnStoreId || trip.pickupStoreId || 1) }} 还车</p>
      </section>
      <form class="box" @submit.prevent="refresh">
        <h3>确认行程</h3>
        <div class="tabs">
          <button type="button" :class="{on: mode === 'DAY'}" :disabled="busy" @click="mode = 'DAY'">自然日租</button>
          <button type="button" :class="{on: mode === 'TIME'}" :disabled="busy" @click="mode = 'TIME'">分时预约</button>
        </div>
        <div v-if="session.user?.role === 'USER' && licenseNotice" class="license-gate" :class="licenseNotice.tone" role="status" aria-live="polite">
          <div class="split">
            <strong>{{ licenseNotice.title }}</strong>
            <span class="pill">{{ licenseNotice.status }}</span>
          </div>
          <p v-if="licenseNotice.detail" class="sub">{{ licenseNotice.detail }}</p>
          <div class="row">
            <button v-if="licenseNotice.action === 'retry'" type="button" class="soft" :disabled="busy" @click="loadLicense">重试</button>
            <button v-else type="button" class="soft" :disabled="busy" @click="openLicense">{{ licenseNotice.actionLabel }}</button>
          </div>
        </div>
        <div v-if="mode === 'TIME'" class="cols">
          <label>取车时刻（北京时间）
            <input v-model="start" type="date" :min="today()" :disabled="busy" required>
            <select v-model="startTime" :disabled="busy" aria-label="取车时刻">
              <option v-for="s in slots" :key="s" :value="s">{{ s }}</option>
            </select>
          </label>
          <label>还车时刻（北京时间）
            <input v-model="end" type="date" :min="start" :disabled="busy" required>
            <select v-model="endTime" :disabled="busy" aria-label="还车时刻">
              <option v-for="s in slots" :key="s" :value="s">{{ s }}</option>
            </select>
          </label>
        </div>
        <div v-else class="cols">
          <label>取车日期<input v-model="start" type="date" :min="today()" :disabled="busy" required></label>
          <label>还车日期<input v-model="end" type="date" :min="start" :disabled="busy" required></label>
        </div>
        <button v-if="!confirming && !price && car && !busy" type="button" class="soft full" @click="changeStep(true)">调整保障、套餐与优惠</button>
        <template v-if="confirming">
        <div v-if="plans.length || packages.length" class="cols">
          <label v-if="plans.length">保障方案
            <select v-model="protectionPlanId" :disabled="busy">
              <option :value="undefined">不购买保障</option>
              <option v-for="plan in plans" :key="plan.id" :value="plan.id">
                {{ plan.name }} · ¥{{ plan.dailyFee }}/天
              </option>
            </select>
          </label>
          <label v-if="packages.length">租赁套餐
            <select v-model="packageCode" :disabled="busy">
              <option value="">不使用套餐</option>
              <option v-for="item in packages" :key="item.id" :value="item.code" :disabled="fullDays < item.minDays">
                {{ item.name }} · 满 {{ item.minDays }} 个完整日 · {{ Number((item.discountRate * 10).toFixed(2)) }} 折
              </option>
            </select>
          </label>
        </div>
        <p v-if="selectedPlan" class="sub">免赔额 ¥{{ selectedPlan.deductible }}。{{ selectedPlan.terms }}</p>
        <p v-if="packageIneligible" class="note warning" role="status">当前租期不满足所选套餐，请调整租期或选择其他套餐。</p>
        <p v-if="optionError" class="sub" role="status">{{ optionError }} <button type="button" :disabled="busy" @click="loadOptions">重试</button></p>
        <label v-if="coupons.length">优惠券
          <select v-model="couponCode" :disabled="busy">
            <option value="">不使用优惠券</option>
            <option v-for="coupon in coupons" :key="coupon.id" :value="coupon.code">
              {{ coupon.name }} · 租金满 ¥{{ coupon.minSpend }} 可用
            </option>
          </select>
        </label>
        <p v-if="couponError" class="sub" role="status">暂时无法加载券包，仍可继续预订。</p>
        <label class="points-option">
          <span><input v-model="usePoints" type="checkbox" :disabled="busy || pointsBalance < 10000"> 使用积分抵扣</span>
          <small>可用 {{ pointsBalance }} 积分，每满 10,000 积分抵 10 元；取消、拒绝或过期退回，结算后正式扣减。</small>
        </label>
        <p v-if="pointsError" class="sub" role="status">{{ pointsError }}</p>
        </template>
        <button class="soft full" :disabled="busy || optionsLoading || packageIneligible">更新{{ mode === 'TIME' ? '时刻' : '日期' }}与报价</button>
        <p v-if="error" role="alert" class="note warning">{{ error }}</p>
        <template v-if="price">
          <p v-if="!confirming" class="split">预估总价<strong>¥{{ price.total }}</strong></p>
          <QuoteDetails v-else :quote="price" :start="start" />
          <p class="note">{{ name(price.pickupStoreId) }} 取车 → {{ name(price.returnStoreId) }} 还车。{{ mode === 'TIME'
            ? '分时订单按北京时间半小时一档，须在门店营业时间内。整备间隔按计价规则判断，约定取车前后各 2 小时内可办理出车，未取车保留至约定取车后 2 小时或约定归还时刻（取较早者）。提前还车可在订单详情申请退款，按实际租期重算差额。'
            : '提前还车可在订单详情申请按实际租期重算退款；超期按原基础日租补收。' }}</p>
          <p v-if="session.user?.role === 'ADMIN'">管理员可试算费用，预约由租车用户本人提交。</p>
          <button v-else-if="!confirming" type="button" class="go full" :disabled="busy" @click="changeStep(true)">立即预订</button>
          <button v-else type="button" class="go full" :disabled="busy" @click="submit">提交预约</button>
        </template>
      </form>
    </div>
    <section v-if="!confirming" class="box vehicle-reviews">
      <div class="split">
        <h3><DriveIcon name="tag" />用户评价</h3>
        <span class="sub">共 {{ reviewData?.total ?? 0 }} 条</span>
      </div>
      <p v-if="reviewError" role="alert" class="error">{{ reviewError }}</p>
      <p v-else-if="reviewLoading" class="sub">正在加载评价…</p>
      <p v-else-if="!reviewData?.items.length" class="sub">这辆车还没有评价。已结算的订单可以在订单详情中评价一次。</p>
      <template v-else>
        <div class="review-list">
          <article v-for="item in reviewData.items" :key="item.id" class="review-item">
            <div class="stars" :aria-label="item.rating + ' 星'">
              <span v-for="n in 5" :key="n" :class="{ on: n <= item.rating }" aria-hidden="true">★</span>
              <b>{{ item.rating }} 分</b>
            </div>
            <p class="content">{{ item.content }}</p>
            <p class="sub">{{ formatter.format(new Date(item.createdAt)) }} · 已结算订单用户</p>
          </article>
        </div>
        <div v-if="reviewData.total > 5" class="split review-pager">
          <button :disabled="reviewPage === 1 || reviewLoading" @click="loadReviews(reviewPage - 1)">上一页</button>
          <span class="sub">第 {{ reviewPage }} 页 / 共 {{ Math.ceil(reviewData.total / 5) }} 页</span>
          <button :disabled="reviewPage * 5 >= reviewData.total || reviewLoading" @click="loadReviews(reviewPage + 1)">下一页</button>
        </div>
      </template>
    </section>
  </div>
</template>

<style scoped>
@media(min-width:961px) {
  .two.checkout { grid-template-columns:minmax(300px, .8fr) minmax(0,1.2fr) }
}
.checkout .photo { max-width:320px; margin:auto }

.vehicle-reviews { margin-top:24px; }
.vehicle-reviews h3 { display:flex; align-items:center; gap:8px; }
.review-list { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:0 24px; margin-top:8px; }
.review-item { padding:14px 0; border-top:1px solid var(--line); }
.stars { display:flex; align-items:center; gap:3px; }
.stars span { font-size:19px; line-height:1; color:#cbd5e1; }
.stars span.on { color:#f5a623; }
.stars b { margin-left:6px; font-size:14px; }
.content { margin:8px 0 4px; white-space:pre-wrap; overflow-wrap:anywhere; }
.review-pager { margin-top:12px; }
.license-gate { border:1px solid var(--line); border-radius:10px; padding:12px 14px; margin:12px 0; background:#f7faff; }
.license-gate.warn { border-color:#f0c27a; background:#fff8ed; }
.license-gate.ok { border-color:#b6e3ca; background:#f2fbf6; }
.license-gate .row { margin-top:8px; }
.license-gate .pill { background:#eef3fa; color:#435573; }
.license-gate.ok .pill { background:#e5f8ef; color:#0b7949; }
.license-gate.warn .pill { background:#fff0ee; color:#b93c2a; }
.license-gate .sub { margin:6px 0 0; }
.points-option { display:grid; gap:4px; margin-top:12px; }
.points-option span { display:flex; align-items:center; gap:8px; font-weight:600; }
.points-option input { width:auto; }
.points-option small { color:var(--muted); font-size:12px; line-height:1.5; }
@media(max-width:760px) { .review-list { grid-template-columns:1fr; } }
</style>
