<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useSession } from '../../../stores/session'
import { request } from '../../../api/client'
import type { Order, Page } from '../../../api/order'
import { vehicle, type Vehicle } from '../../../api/vehicle'
import { promotions, type CouponRule } from '../../../api/pricing'
import {
  claimCoupon, getPoints, listFavorites, listMyCoupons, listMyReviews, memberError, removeFavorite,
  type Favorite, type MemberReview, type Points, type UserCoupon,
} from '../../../api/member'
import DriveIcon from '../../../components/DriveIcon.vue'
import CarPhoto from '../../../components/CarPhoto.vue'

const router = useRouter()
const session = useSession()
const isUser = computed(() => session.user?.role === 'USER')
const tab = ref('points')
const tabs = [
  { key: 'points', label: '积分明细' },
  { key: 'favorites', label: '我的收藏' },
  { key: 'reviews', label: '订单评价' },
  { key: 'coupons', label: '我的券包' },
]
const points = ref<Points>()
const favorites = ref<Favorite[]>([])
const favCars = ref<Record<string, Vehicle | null>>({})
const reviews = ref<MemberReview[]>([])
const orders = ref<Order[]>([])
const loading = ref(false)
const error = ref('')
const busyFav = ref<number | null>(null)
const coupons = ref<UserCoupon[]>([])
const couponRules = ref<CouponRule[]>([])
const couponBusy = ref('')
const couponError = ref('')
const couponSuccess = ref('')
let loadToken = 0
const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

function formatDate(value: string) {
  return formatter.format(new Date(value)).replaceAll('/', '-')
}
async function loadSettledOrders() {
  const all: Order[] = []
  for (let page = 1; page <= 1000; page++) {
    const batch = await request<Page<Order>>('/orders?status=SETTLED&page=' + page + '&size=100')
    all.push(...batch.items)
    if (!batch.items.length || all.length >= batch.total) break
  }
  return all
}
async function load() {
  if (!isUser.value) return
  const token = ++loadToken
  loading.value = true
  error.value = ''
  try {
    const [p, f, r, o, c, promo] = await Promise.all([
      getPoints(), listFavorites(), listMyReviews(), loadSettledOrders(), listMyCoupons(),
      promotions().catch(() => ({ packages: [], coupons: [] })),
    ])
    const cars: Record<string, Vehicle | null> = {}
    await Promise.all(f.map(async item => {
      try { cars[String(item.vehicleId)] = await vehicle(String(item.vehicleId)) }
      catch { cars[String(item.vehicleId)] = null }
    }))
    if (token !== loadToken) return
    points.value = p
    favorites.value = f
    reviews.value = r
    orders.value = o
    favCars.value = cars
    coupons.value = c
    couponRules.value = promo.coupons
  } catch (e) {
    if (token === loadToken) error.value = memberError(e)
  } finally {
    if (token === loadToken) loading.value = false
  }
}
watch(isUser, value => { if (value) void load() }, { immediate: true })

const pendingOrders = computed(() => {
  const reviewed = new Set(reviews.value.map(item => String(item.orderId)))
  return orders.value.filter(order => !reviewed.has(order.id))
})
const myReviewRows = computed(() => reviews.value.map(review => ({
  review,
  order: orders.value.find(order => order.id === String(review.orderId)),
})))
const ownedCouponCodes = computed(() => new Set(coupons.value.map(item => item.code)))
const couponStatusLabel: Record<string, string> = {
  AVAILABLE: '可使用', HELD: '订单占用中', USED: '已使用',
  EXPIRED: '已过期', INACTIVE: '已停用', NOT_STARTED: '未生效',
}
const foldText = (rate: number) => (rate * 10).toFixed(1).replace(/\.0$/, '')
function couponValueText(coupon: { kind: 'AMOUNT' | 'RATE', value: number }) {
  return coupon.kind === 'AMOUNT' ? '立减 ¥' + Number(coupon.value) : foldText(coupon.value) + ' 折'
}
function couponConditionText(coupon: {
  kind: 'AMOUNT' | 'RATE', minSpend: number, maxDiscount: number | null,
}) {
  const parts = [Number(coupon.minSpend) > 0 ? '租金满 ¥' + Number(coupon.minSpend) + ' 可用' : '无门槛']
  if (coupon.kind === 'RATE' && coupon.maxDiscount != null) parts.push('最高减 ¥' + Number(coupon.maxDiscount))
  return parts.join(' · ')
}
function couponValidity(from: string | null, until: string | null) {
  if (!from && !until) return '长期有效'
  if (from && until) return from.slice(0, 10) + ' 至 ' + until.slice(0, 10)
  if (from) return from.slice(0, 10) + ' 起生效'
  return '有效期至 ' + until!.slice(0, 10)
}
async function claimCouponByCode(code: string) {
  if (couponBusy.value) return
  couponBusy.value = code
  couponError.value = ''
  couponSuccess.value = ''
  try {
    const claimed = await claimCoupon(code)
    const index = coupons.value.findIndex(item => item.id === claimed.id)
    if (index >= 0) coupons.value.splice(index, 1, claimed)
    else coupons.value.unshift(claimed)
    couponSuccess.value = '已领取「' + claimed.name + '」，可以在我的券包中查看。'
  } catch (e) { couponError.value = memberError(e) }
  finally { couponBusy.value = '' }
}
function carOf(vehicleId: number) { return favCars.value[String(vehicleId)] }
function modelOf(vehicleId: number) { return carOf(vehicleId)?.model ?? '' }
async function unfavorite(item: Favorite) {
  if (busyFav.value !== null) return
  busyFav.value = item.vehicleId
  error.value = ''
  try {
    await removeFavorite(String(item.vehicleId))
    favorites.value = favorites.value.filter(entry => entry.vehicleId !== item.vehicleId)
  } catch (e) { error.value = memberError(e) }
  finally { busyFav.value = null }
}
function goFavorite(item: Favorite) {
  if (!carOf(item.vehicleId)) return
  void router.push({ path: '/portal/book', query: { vehicleId: String(item.vehicleId) } })
}
function openOrder(id: string) {
  void router.push({ path: '/portal/orders', query: { id } })
}
</script>

<template>
  <div class="wrap">
    <div class="split title">
      <h2>会员中心</h2>
      <button class="soft" @click="router.push('/portal/profile')">返回个人资料</button>
    </div>
    <div v-if="!isUser" class="box">
      <h3><DriveIcon name="coins" />会员中心</h3>
      <p>会员中心仅面向普通租车用户。请使用租车用户账号登录后查看积分、收藏和订单评价。</p>
    </div>
    <template v-else>
      <p v-if="error" class="note warning" role="alert">{{ error }}</p>
      <div class="member-stats">
          <article class="box stat"><span>可用积分</span><strong>{{ loading && !points ? '—' : points?.total ?? 0 }}</strong><small>评价成功后按实收入账</small></article>
        <article class="box stat"><span>收藏车辆</span><strong>{{ loading && !orders.length && !favorites.length ? '—' : favorites.length }}</strong><small>登录后跨会话保留</small></article>
        <article class="box stat"><span>待评价订单</span><strong>{{ loading ? '—' : pendingOrders.length }}</strong><small>仅已结算本人订单</small></article>
        <article class="box stat"><span>已发表评价</span><strong>{{ loading ? '—' : reviews.length }}</strong><small>每笔订单一次</small></article>
      </div>
      <div class="tabs pad" role="tablist" aria-label="会员功能">
        <button v-for="item in tabs" :key="item.key" role="tab" :aria-selected="tab === item.key"
          :class="{ on: tab === item.key }" @click="tab = item.key">{{ item.label }}</button>
      </div>
      <p v-if="loading" class="box empty">正在加载会员信息…</p>
      <template v-else>
        <section v-if="tab === 'points'" class="box">
          <div class="split">
            <div>
              <h3><DriveIcon name="coins" />积分明细</h3>
              <p class="sub">已结算订单评价成功后，按订单实收每满 1 元积 1 分（向下取整），每单只入账一次。每满 10,000 积分可在预订时抵 10 元；下单占用，取消、拒绝或过期退回，结算后正式扣减。</p>
            </div>
            <strong class="total-points">{{ points?.total ?? 0 }}<small> 积分</small></strong>
          </div>
          <p v-if="!points?.entries.length" class="empty">还没有积分记录。已结算订单评价成功后，积分流水会显示在这里。</p>
          <ul v-else class="ledger">
            <li v-for="entry in points.entries" :key="entry.id">
              <div>
                <b>{{ entry.reason }}</b>
                <span class="sub">订单 #{{ entry.orderId }} · {{ formatDate(entry.createdAt) }}
                  <button class="link" @click="openOrder(String(entry.orderId))">查看订单</button>
                </span>
              </div>
              <strong :class="entry.points >= 0 ? 'plus' : 'minus'">{{ entry.points > 0 ? '+' : '' }}{{ entry.points }}</strong>
            </li>
          </ul>
        </section>

        <section v-else-if="tab === 'favorites'" class="box">
          <div class="split">
            <div>
              <h3><DriveIcon name="heart" />我的收藏</h3>
              <p class="sub">收藏保存在服务端账号下，退出或换会话后仍可读取；在选车页点击爱心即可收藏或取消。</p>
            </div>
            <button class="soft" @click="router.push('/portal/vehicles?saved=1')">在选车页仅看收藏</button>
          </div>
          <p v-if="!favorites.length" class="empty">还没有收藏车辆。
            <button class="soft" @click="router.push('/portal/vehicles')">去选车</button>
          </p>
          <div v-else class="favorite-grid">
            <article v-for="item in favorites" :key="item.vehicleId" class="favorite">
              <CarPhoto v-if="carOf(item.vehicleId)" :model="modelOf(item.vehicleId)" card
                @click="goFavorite(item)" />
              <div v-else class="gone">车辆 #{{ item.vehicleId }} 暂不可查看</div>
              <h4>{{ carOf(item.vehicleId)?.model || '车辆 #' + item.vehicleId }}</h4>
              <p v-if="carOf(item.vehicleId)" class="sub">
                {{ carOf(item.vehicleId)?.category }} · {{ carOf(item.vehicleId)?.seats }} 座
                · ¥{{ Number(carOf(item.vehicleId)?.dailyPrice) }} / 天
              </p>
              <p v-else class="sub">车辆已下架或不可见，可取消收藏。</p>
              <div class="row">
                <button class="go" :disabled="!carOf(item.vehicleId)" @click="goFavorite(item)">立即租车</button>
                <button class="soft" :disabled="busyFav !== null" @click="unfavorite(item)">
                  {{ busyFav === item.vehicleId ? '正在取消…' : '取消收藏' }}
                </button>
              </div>
            </article>
          </div>
        </section>

        <section v-else-if="tab === 'reviews'">
          <div class="box">
            <div class="split">
              <div>
                <h3><DriveIcon name="tag" />订单评价</h3>
                <p class="sub">仅本人已结算订单可以评价，每笔订单一次、1～5 星。评价成功后按订单实收整数元发放积分；每单只入账一次。</p>
              </div>
              <button class="soft" @click="router.push('/portal/orders')">查看全部订单</button>
            </div>
          </div>
          <div class="review-columns">
            <div class="box">
              <h4>待评价（{{ pendingOrders.length }}）</h4>
              <p v-if="!pendingOrders.length" class="sub">暂无待评价的已结算订单。</p>
              <article v-for="order in pendingOrders" :key="order.id" class="pending">
                <div class="split"><b>{{ order.model }}</b><span class="tag">已结算</span></div>
                <p class="sub">订单 {{ order.orderNo }} · {{ order.startDate }} 至 {{ order.endDate }}
                  <template v-if="order.settlement"> · 实收 ¥{{ order.settlement.paidAmount }}</template>
                </p>
                <button class="go" @click="openOrder(order.id)">去评价</button>
              </article>
            </div>
            <div class="box">
              <h4>我的评价（{{ reviews.length }}）</h4>
              <p v-if="!reviews.length" class="sub">还没有评价。订单结算后打开订单详情即可评价。</p>
              <article v-for="row in myReviewRows" :key="row.review.id" class="my-review">
                <div class="stars" :aria-label="row.review.rating + ' 星'">
                  <span v-for="n in 5" :key="n" :class="{ on: n <= row.review.rating }" aria-hidden="true">★</span>
                  <small class="sub">{{ row.review.rating }} 分</small>
                </div>
                <p class="content">{{ row.review.content }}</p>
                <p class="sub">
                  {{ row.order?.model || '车辆 #' + row.review.vehicleId }}
                  · {{ row.order ? '订单 ' + row.order.orderNo : '订单 #' + row.review.orderId }}
                  · {{ formatDate(row.review.createdAt) }}
                  <button class="link" @click="openOrder(String(row.review.orderId))">查看订单</button>
                </p>
              </article>
            </div>
          </div>
        </section>

        <template v-else>
          <div class="box coupon-wallet">
            <div class="split">
              <div>
                <h3><DriveIcon name="tag" />我的券包（{{ coupons.length }}）</h3>
                <p class="sub">每种券限领一张。预订时可选用优惠券，订单结算时核销。交车前取消、拒绝或过期后，可继续使用仍在有效期内的券。</p>
              </div>
              <button class="soft" @click="router.push('/portal/offers')">查看优惠活动</button>
            </div>
            <p v-if="couponError" class="error" role="alert">{{ couponError }}</p>
            <p v-if="couponSuccess" class="success" role="status">{{ couponSuccess }}</p>
            <p v-if="!coupons.length" class="empty">券包还是空的，可在下方领取可领取的优惠券。</p>
            <div v-else class="coupon-grid">
              <article v-for="coupon in coupons" :key="coupon.id" class="coupon-card"
                :class="coupon.displayStatus.toLowerCase()">
                <div class="split">
                  <b>{{ coupon.name }}</b>
                  <span class="coupon-status">{{ couponStatusLabel[coupon.displayStatus] || coupon.displayStatus }}</span>
                </div>
                <strong class="coupon-value">{{ couponValueText(coupon) }}</strong>
                <p class="sub">{{ couponConditionText(coupon) }}</p>
                <p class="sub">{{ couponValidity(coupon.validFrom, coupon.validUntil) }}</p>
                <p v-if="coupon.orderId" class="sub">订单 #{{ coupon.orderId }}
                  <button class="link" @click="openOrder(String(coupon.orderId))">查看订单</button>
                </p>
                <p v-else-if="coupon.displayStatus === 'AVAILABLE'" class="sub">预订车辆时可以选择此券。</p>
                <p v-else-if="coupon.displayStatus === 'EXPIRED'" class="sub">已超过有效期，无法使用。</p>
                <p v-else-if="coupon.displayStatus === 'INACTIVE'" class="sub">优惠规则已停用，无法使用。</p>
                <p v-else-if="coupon.displayStatus === 'NOT_STARTED'" class="sub">尚未到生效时间。</p>
                <p v-else-if="coupon.displayStatus === 'USED'" class="sub">已随结算订单核销，积分不受影响。</p>
              </article>
            </div>
          </div>
          <div class="box claim-box">
            <div class="split">
              <div>
                <h3><DriveIcon name="tag" />可领取优惠券（{{ couponRules.length }}）</h3>
                <p class="sub">以下规则来自 B 发布的优惠目录；已领取过的券会标记为已领取。</p>
              </div>
            </div>
            <p v-if="!couponRules.length" class="sub">当前没有可选优惠规则。</p>
            <div v-else class="coupon-grid">
              <article v-for="rule in couponRules" :key="rule.id" class="coupon-card rule">
                <div class="split">
                  <b>{{ rule.name }}</b>
                  <span v-if="ownedCouponCodes.has(rule.code)" class="coupon-status">已领取</span>
                </div>
                <strong class="coupon-value">{{ couponValueText(rule) }}</strong>
                <p class="sub">{{ couponConditionText(rule) }}</p>
                <p class="sub">{{ couponValidity(rule.validFrom, rule.validUntil) }}</p>
                <button class="go" :disabled="ownedCouponCodes.has(rule.code) || couponBusy !== ''"
                  @click="claimCouponByCode(rule.code)">
                  {{ ownedCouponCodes.has(rule.code) ? '已领取' : couponBusy === rule.code ? '正在领取…' : '领取优惠券' }}
                </button>
              </article>
            </div>
          </div>
        </template>
      </template>
    </template>
  </div>
</template>

<style scoped>
.member-stats { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:16px; }
.stat { padding:18px 20px; }
.stat > * + * { margin-top:4px; }
.stat span { display:block; color:var(--muted); font-size:13px; }
.stat strong { display:block; font-size:30px; line-height:1.2; color:#0c1a33; }
.stat small { display:block; color:var(--muted); }
.total-points { font-size:34px; color:#075ed5; white-space:nowrap; }
.total-points small { font-size:14px; color:var(--muted); font-weight:600; }
.ledger { list-style:none; margin:18px 0 0; padding:0; }
.ledger li { display:flex; align-items:center; justify-content:space-between; gap:14px; padding:14px 0; border-top:1px solid var(--line); }
.ledger li div { display:grid; gap:4px; min-width:0; }
.ledger .plus { color:#087443; font-size:20px; white-space:nowrap; }
.ledger .minus { color:#b93c2a; font-size:20px; white-space:nowrap; }
.link { padding:0; background:none; color:#075ed5; text-decoration:underline; font-size:inherit; }
.favorite-grid { display:grid; grid-template-columns:repeat(auto-fill,minmax(220px,1fr)); gap:18px; margin-top:18px; }
.favorite { border:1px solid var(--line); border-radius:12px; padding:16px; min-width:0; }
.favorite h4 { margin:10px 0 2px; font-size:18px; }
.favorite .row { margin-top:12px; }
.gone { display:grid; place-items:center; min-height:132px; border-radius:10px; background:#eef3fa; color:var(--muted); }
.review-columns { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:18px; margin-top:18px; }
.review-columns h4 { margin:0 0 8px; font-size:17px; }
.pending,.my-review { border-top:1px solid var(--line); padding:14px 0; }
.pending .go { margin-top:10px; }
.stars { display:flex; align-items:center; gap:3px; }
.stars span { font-size:19px; color:#cbd5e1; line-height:1; }
.stars span.on { color:#f5a623; }
.stars small { margin-left:6px; }
.content { white-space:pre-wrap; overflow-wrap:anywhere; margin:8px 0 4px; }
.coupon-wallet .error { color:#b93c2a; }
.coupon-wallet .success { color:#087443; font-weight:600; }
.claim-box { margin-top:18px; }
.coupon-grid { display:grid; grid-template-columns:repeat(auto-fill,minmax(230px,1fr)); gap:16px; margin-top:16px; }
.coupon-card { border:1px solid var(--line); border-radius:12px; padding:16px; display:flex; flex-direction:column; gap:6px; min-width:0; }
.coupon-card b { font-size:16px; }
.coupon-value { font-size:24px; color:#075ed5; line-height:1.25; }
.coupon-status { font-size:12px; font-weight:700; padding:3px 9px; border-radius:20px; background:#e5f8ef; color:#0b7949; white-space:nowrap; }
.coupon-card.held .coupon-status,.coupon-card.not_started .coupon-status { background:#fff7e6; color:#9a6400; }
.coupon-card.used .coupon-status,.coupon-card.expired .coupon-status,.coupon-card.inactive .coupon-status { background:#eef3fa; color:#5b6b82; }
.coupon-card.used,.coupon-card.expired,.coupon-card.inactive { opacity:.78; }
.coupon-card .go { margin-top:auto; }
.coupon-card.rule { background:#f7fbff; }
@media(max-width:900px) {
  .member-stats { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .review-columns { grid-template-columns:1fr; }
}
</style>
