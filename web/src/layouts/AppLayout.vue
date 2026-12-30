<script setup lang="ts">
import { computed, nextTick, ref, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { HomeFilled, DataAnalysis, Tickets, Checked, Location, Service, Van, Connection, OfficeBuilding,
  PriceTag, User, Postcard, Reading, Picture, Fold, Expand, Menu } from '@element-plus/icons-vue'
import { tasks } from '../api/workflow'
import { listServiceRequests } from '../api/trip'
import { listLicenseSubmissions } from '../api/license'
import BrandMark from '../components/BrandMark.vue'
import DriveIcon from '../components/DriveIcon.vue'
import ServiceStatus from '../components/ServiceStatus.vue'
import { useSession } from '../stores/session'
import { connectInbox, inboxChanged, listMessages, type InboxConnection } from '../api/message'
import { request } from '../api/client'
import type { Order, Page } from '../api/order'

const route = useRoute()
const router = useRouter()
const session = useSession()
const menu = ref<HTMLDetailsElement>()
const error = ref('')
const unread = ref(false)
const busy = ref(false)
const selfPrompt = ref<HTMLDialogElement>()
const selfPromptOrder = ref<Order>()
let selfPromptBusy = false
const SELF_PROMPT_KEY = 'driveflow:self-pickup-prompt:'
const promptedThisSession = new Set<string>()

function promptKey(order: Order) { return SELF_PROMPT_KEY + order.id + ':' + (order.orderVersion ?? 0) }
function promptSeen(order: Order) {
  const key = promptKey(order)
  if (promptedThisSession.has(key)) return true
  try { return localStorage.getItem(key) === '1' }
  catch { return false }
}
function markPromptSeen(order: Order) {
  const key = promptKey(order)
  promptedThisSession.add(key)
  try { localStorage.setItem(key, '1') }
  catch { /* 本地存储不可用时仍可正常办理自助取车 */ }
}
function promptTime(value?: string | null) {
  if (!value) return ''
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return ''
  const parts = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  }).formatToParts(d)
  const get = (type: string) => parts.find(p => p.type === type)?.value ?? ''
  return `${get('month')}-${get('day')} ${get('hour')}:${get('minute')}`
}
/**
 * 普通用户订单审核通过后提醒进入自助取车。只在门店已开通自助取车、且该订单版本尚未提示过时弹出，
 * 不改变订单状态，也不代替租车审批。管理员视图不弹。
 */
async function offerSelfPickup() {
  if (route.meta.admin || session.user?.role !== 'USER' || selfPromptBusy || selfPrompt.value?.open) return
  selfPromptBusy = true
  try {
    const pending = await request<Page<Order>>('/orders?status=APPROVED&page=1&size=20')
    for (const order of pending.items) {
      if (promptSeen(order)) continue
      if (route.meta.admin || session.user?.role !== 'USER') return
      const cap = await request<{ selfCheckout: boolean }>('/stores/' + order.pickupStoreId + '/self-service')
      if (!cap.selfCheckout) continue
      if (route.meta.admin || session.user?.role !== 'USER') return
      selfPromptOrder.value = order
      await nextTick()
      if (!selfPrompt.value?.open) selfPrompt.value?.showModal()
      // 用户正停在该订单详情页（SSE 不可用时也靠轮询发现审批结果）：通知详情重新拉取订单。
      if (route.path === '/portal/orders' && String(route.query.id) === String(order.id))
        window.dispatchEvent(new Event(inboxChanged))
      return
    }
  } catch { /* 提示失败不阻断站内信与页面操作 */ }
  finally { selfPromptBusy = false }
}
function dismissSelfPrompt() {
  if (selfPromptOrder.value) markPromptSeen(selfPromptOrder.value)
  selfPrompt.value?.close()
  selfPromptOrder.value = undefined
}
function enterSelfPickup() {
  const order = selfPromptOrder.value
  if (!order) return
  markPromptSeen(order)
  selfPrompt.value?.close()
  selfPromptOrder.value = undefined
  void router.push({ path: '/portal/orders', query: { id: order.id, view: 'service', selfService: '1' } })
}
const links = [
  ['首页', '/portal'], ['车辆租赁', '/portal/vehicles'], ['优惠活动', '/portal/offers'],
  ['新闻资讯', '/portal/news'], ['帮助中心', '/portal/help'], ['我的订单', '/portal/orders'],
]
const visibleLinks = computed(() => session.user ? links : [['新闻资讯', '/portal/news']])
const collapsed = ref(false)
const drawer = ref<HTMLDialogElement>()
const groups = [
  { title:'工作概览', items:[['工作台','/admin',HomeFilled], ['经营大屏','/admin/dashboard',DataAnalysis]] },
  { title:'业务办理', items:[['订单管理','/admin/orders',Tickets], ['审批任务','/admin/tasks',Checked],
    ['门店与还车','/admin/stores',Location], ['车辆调拨','/admin/transfers',Connection],
    ['服务工单','/admin/service-requests',Service]] },
  { title:'资源管理', items:[['车辆管理','/admin/vehicles',Van], ['门店配置','/admin/store-config',OfficeBuilding],
    ['计价规则','/admin/pricing',PriceTag]] },
  { title:'用户管理', items:[['账号管理','/admin/users',User], ['驾驶资格审核','/admin/licenses',Postcard]] },
  { title:'内容管理', items:[['资讯管理','/admin/news',Reading], ['图片上传','/admin/files',Picture]] },
] as const
const adminGroups = computed(() => groups.map(group => ({
  title: group.title,
  items: group.items.filter(([,path]) => !session.user?.storeId || router.resolve(path).meta.branch),
})).filter(group => group.items.length))
const counts = ref<Record<string,number>>({})
let revision = 0
async function refreshCounts() {
  const current = ++revision
  if (!route.meta.admin || !session.user) { counts.value = {}; return }
  const pending = Promise.all((['RESERVATION','MODIFY','EXTEND'] as const)
    .map(kind => tasks('PENDING',1,kind))).then(pages => pages.reduce((sum,p) => sum + p.total,0))
  const requests: [string, Promise<number>][] = [
    ['/admin/tasks',pending],
    ['/admin/service-requests',listServiceRequests('SUBMITTED',1,1).then(page => page.total)],
  ]
  if (!session.user.storeId) requests.push(['/admin/licenses',listLicenseSubmissions('PENDING_REVIEW',1,1).then(page => page.total)])
  const results = await Promise.all(requests.map(async ([path,total]) => [path,await total.catch(() => 0)] as const))
  if (current === revision) counts.value = Object.fromEntries(results)
}
watch(() => [route.path, session.user?.id], () => { counts.value = {}; void refreshCounts() }, { immediate:true })
function isActive(path: string) {
  return route.path === path || (path !== '/admin' && route.path.startsWith(path + '/'))
    || (route.path === '/portal/book' && path === '/portal/vehicles')
}
async function exit() {
  busy.value = true
  try { await session.signOut() }
  catch { error.value = '退出失败，请检查连接后重试' }
  finally { busy.value = false }
}
let inboxSocket: InboxConnection | undefined
let checkingInbox = false
let inboxCheckAgain = false
async function checkInbox() {
  if (route.meta.admin || !session.user) return
  if (checkingInbox) {
    inboxCheckAgain = true
    return
  }
  checkingInbox = true
  try {
    do {
      inboxCheckAgain = false
      try { unread.value = (await listMessages(true, 1, 1)).total > 0 }
      catch { unread.value = false }
    } while (inboxCheckAgain)
  } finally {
    checkingInbox = false
    void offerSelfPickup()
  }
}
function syncInbox() {
  const needed = !route.meta.admin && !!session.user
  if (needed && !inboxSocket) {
    const refresh = () => {
      void checkInbox()
      window.dispatchEvent(new Event(inboxChanged))
    }
    inboxSocket = connectInbox(refresh, refresh)
  } else if (!needed && inboxSocket) {
    inboxSocket.close()
    inboxSocket = undefined
  }
}
watch(() => [route.fullPath, route.meta.admin, session.user?.id], () => {
  drawer.value?.close()
  if (menu.value) menu.value.open = false
  if (route.meta.admin || session.user?.role !== 'USER') {
    selfPrompt.value?.close()
    selfPromptOrder.value = undefined
  }
  void checkInbox()
  syncInbox()
}, { immediate: true })
const countTimer = window.setInterval(() => { if (route.meta.admin && !document.hidden) void refreshCounts() }, 60000)
const timer = window.setInterval(checkInbox, 5000)
onUnmounted(() => {
  clearInterval(countTimer)
  clearInterval(timer)
  inboxSocket?.close()
  selfPrompt.value?.close()
})
</script>

<template>
  <div :class="{ landing: route.path === '/portal', workspace: route.meta.admin, compact: collapsed }">
  <header>
    <nav class="wrap">
      <button v-if="route.meta.admin" class="mobile-menu" aria-label="打开管理导航" @click="drawer?.showModal()"><Menu /></button>
      <button class="brand" @click="router.push(route.meta.admin ? '/admin' : '/portal')"><BrandMark /></button>
      <div v-if="!route.meta.admin" class="navlinks">
        <button v-for="[name, path] in visibleLinks" :key="path"
          :class="{ active: isActive(path) }"
          @click="router.push(path)">{{ name }}</button>
      </div>
      <div v-if="route.meta.admin" class="userbar">
        <button class="line" @click="router.push('/portal')">切换至用户端</button>
        <button :disabled="busy" @click="exit">退出</button>
      </div>
      <div v-else-if="session.user" class="userbar">
        <button aria-label="站内消息" class="bell" @click="router.push('/portal/messages')">
          <DriveIcon name="bell" /><i v-if="unread" />
        </button>
        <details ref="menu" class="account" @keydown.esc="menu!.open = false" @focusout="e => {
          if (!menu?.contains(e.relatedTarget as Node)) menu!.open = false
        }">
          <summary><span class="avatar"><DriveIcon name="person" /></span>个人中心<DriveIcon name="down" /></summary>
          <div class="menu">
            <p class="sub">{{ session.user?.nickname }}</p>
            <button @click="router.push('/portal/profile')"><DriveIcon name="person" />个人资料</button>
            <button @click="router.push('/portal/orders')"><DriveIcon name="order" />我的订单</button>
            <button @click="router.push('/portal/member')"><DriveIcon name="coins" />会员中心</button>
            <button @click="router.push('/portal/vehicles?saved=1')"><DriveIcon name="heart" />我的收藏</button>
            <button v-if="session.user?.role === 'ADMIN'" @click="router.push('/admin')">门店工作台</button>
            <button :disabled="busy" @click="exit">退出登录</button>
          </div>
        </details>
      </div>
      <div v-else class="userbar guest">
        <button class="line" @click="router.push('/login')">登录</button>
        <button class="go" @click="router.push('/register')">注册</button>
      </div>
    </nav>
  </header>
  <template v-if="route.meta.admin">
    <component :is="mobile ? 'dialog' : 'aside'" v-for="mobile in [false,true]" :key="String(mobile)"
      :ref="(el: unknown) => { if (mobile) drawer = el as HTMLDialogElement }"
      class="rail" aria-label="管理导航">
      <div class="rail-heading">
        <b>管理导航</b>
        <button v-if="mobile" aria-label="关闭导航" @click="drawer?.close()">×</button>
        <button v-else :aria-expanded="!collapsed" :aria-label="collapsed ? '展开导航' : '收起导航'" @click="collapsed = !collapsed">
          <component :is="collapsed ? Expand : Fold" />
        </button>
      </div>
      <div v-for="group in adminGroups" :key="group.title" class="rail-group">
        <small>{{ group.title }}</small>
        <RouterLink v-for="[name,path,icon] in group.items" :key="path" :to="path" :title="name"
          :aria-label="name" :class="{chosen:isActive(path)}" @click="drawer?.close()">
          <component :is="icon" /><span>{{ name }}</span><i v-if="counts[path]">{{ counts[path] }}</i>
        </RouterLink>
      </div>
    </component>
  </template>
  <main>
    <p v-if="error" class="wrap error" role="alert">{{ error }}</p>
    <RouterView />
  </main>
  <footer class="wrap sub split">
    <span>驭途出行　·　多门店取还</span>
    <div>
      <button v-if="!route.meta.admin && session.user" @click="router.push('/portal/orders')">我的订单</button>
      <ServiceStatus :key="route.path" :admin="!!route.meta.admin && !session.user?.storeId" />
    </div>
  </footer>
  <dialog ref="selfPrompt" class="self-prompt" aria-labelledby="self-prompt-title" @cancel.prevent="dismissSelfPrompt">
    <template v-if="selfPromptOrder">
      <div class="self-prompt-head">
        <h3 id="self-prompt-title">订单已审核通过</h3>
        <button type="button" class="soft" aria-label="关闭自助取车提示" @click="dismissSelfPrompt">×</button>
      </div>
      <p>订单 <b>{{ selfPromptOrder.orderNo }}</b> 已审核通过{{ selfPromptOrder.startAt ? `，约定取车时间为 ${promptTime(selfPromptOrder.startAt)}` : `，取车日期为 ${selfPromptOrder.startDate}` }}。取车门店已开通自助取车，可进入自助服务办理。</p>
      <p class="self-prompt-tip">到达取车时间并完成付款、押金冻结后，在订单详情 →「单据与自助服务」核对里程、油电、车位并上传照片，模拟解锁成功后即可直接出车。</p>
      <div class="self-prompt-actions">
        <button type="button" class="soft" @click="dismissSelfPrompt">稍后办理</button>
        <button type="button" class="go" @click="enterSelfPickup">进入自助取车</button>
      </div>
    </template>
  </dialog>
  </div>
</template>
<style scoped>
.landing { min-height:100vh; min-height:100dvh; display:flex; flex-direction:column }
.landing main { flex:1; display:flex; flex-direction:column }
.landing footer { margin-block:0; padding-block:clamp(12px,2vh,26px) }
.menu p { padding: 8px 16px; }
.guest { gap: 8px; }
.self-prompt { width: min(480px, 94%); }
.self-prompt-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.self-prompt-head h3 { margin: 0; font-size: 21px; }
.self-prompt-head button { padding: 6px 10px; font-size: 18px; line-height: 1; }
.self-prompt p { margin: 14px 0 0; line-height: 1.7; }
.self-prompt-tip { color: var(--muted); font-size: 14px; }
.self-prompt-actions { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: 10px; margin-top: 20px; }
@media(max-width: 420px) {
  .brand { font-size: 17px; }
  .userbar { gap: 3px; }
  .userbar button { padding: 6px; }
}
.navlinks { overflow-x:auto; min-width:0 }
.workspace { --rail:220px; padding-left:var(--rail) }
.compact { --rail:68px }
.rail { position:fixed; inset:0 auto 0 0; z-index:6; margin:0; width:var(--rail); max-height:none;
  height:100dvh; padding:12px; overflow-y:auto; border:0; border-right:1px solid var(--line); background:white; color:#172b4d }
.rail-heading,.rail a,.rail button { display:flex; align-items:center; justify-content:center; gap:12px }
.rail-heading { justify-content:space-between; padding:0 6px; height:40px }
.rail svg,.mobile-menu svg { width:18px; height:18px; flex:none }
.rail-heading button { padding:6px; font-size:20px }
.rail-group { padding:7px 0 }
.rail-group + .rail-group { border-top:1px solid var(--line) }
.rail small { display:block; font-size:12px; color:#62748d; padding:4px 12px }
.rail a { justify-content:flex-start; height:40px; padding:0 12px; border-radius:8px; font-size:14px; color:#344054; text-decoration:none }
.rail a i { margin-left:auto; color:#075ecc; background:#e7f1ff; padding:1px 6px; font:12px/18px Arial; border-radius:12px }
.compact aside i { display:none }
.rail a:hover { background:#f4f8ff }
.rail a.chosen { background:#e7f1ff; color:#075ecc; font-weight:700 }
.compact aside :is(b,small,span),.mobile-menu { display:none }
.compact aside .rail-heading,.compact aside a { justify-content:center; padding:0 }
dialog.rail { width:230px }
dialog.rail::backdrop { background:#13264455 }
@media(max-width:1100px) {
  .workspace { padding-left:0 }
  .workspace .brand { margin-right:auto }
  .workspace nav { gap:6px }
  aside.rail { display:none }
  .mobile-menu { display:inline-flex; padding:8px; align-items:center }
}
@media(max-width:1050px) {
  nav { flex-wrap:wrap; height:auto; padding-block:8px }
  .navlinks { order:3; width:100%; justify-content:space-between }
}
</style>
