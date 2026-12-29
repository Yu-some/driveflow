<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import BrandMark from '../components/BrandMark.vue'
import DriveIcon from '../components/DriveIcon.vue'
import ServiceStatus from '../components/ServiceStatus.vue'
import { useSession } from '../stores/session'
import { connectInbox, listMessages, type InboxConnection } from '../api/message'

const route = useRoute()
const router = useRouter()
const session = useSession()
const menu = ref<HTMLDetailsElement>()
const error = ref('')
const unread = ref(false)
const busy = ref(false)
const links = [
  ['首页', '/portal'], ['车辆租赁', '/portal/vehicles'], ['优惠活动', '/portal/offers'],
  ['新闻资讯', '/portal/news'], ['帮助中心', '/portal/help'],
]
const visibleLinks = computed(() => session.user ? links : [['新闻资讯', '/portal/news']])
const adminLinks = computed(() => [
  ['工作台', '/admin'], ['门店与还车', '/admin/stores'], ['服务工单', '/admin/service-requests'], ['审批任务', '/admin/tasks'], ['订单管理', '/admin/orders'],
  ['车辆管理', '/admin/vehicles'], ['门店配置', '/admin/store-config'], ['计价规则', '/admin/pricing'],
  ['账号管理', '/admin/users'], ['驾驶资格审核', '/admin/licenses'], ['资讯管理', '/admin/news'], ['图片上传', '/admin/files'],
  ['经营大屏', '/admin/dashboard'],
].filter(([,path]) => !session.user?.storeId || ['/admin','/admin/orders','/admin/tasks','/admin/vehicles','/admin/stores','/admin/files','/admin/dashboard','/admin/service-requests'].includes(path)))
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
  } finally { checkingInbox = false }
}
function syncInbox() {
  const needed = !route.meta.admin && !!session.user
  if (needed && !inboxSocket) {
    inboxSocket = connectInbox(() => void checkInbox(), () => void checkInbox())
  } else if (!needed && inboxSocket) {
    inboxSocket.close()
    inboxSocket = undefined
  }
}
watch(() => [route.fullPath, route.meta.admin, session.user?.id], () => {
  if (menu.value) menu.value.open = false
  void checkInbox()
  syncInbox()
}, { immediate: true })
const timer = window.setInterval(checkInbox, 5000)
onUnmounted(() => {
  clearInterval(timer)
  inboxSocket?.close()
})
</script>

<template>
  <header>
    <nav class="wrap">
      <button class="brand" @click="router.push(route.meta.admin ? '/admin' : '/portal')"><BrandMark /></button>
      <div class="navlinks">
        <button v-for="[name, path] in route.meta.admin ? adminLinks : visibleLinks" :key="path"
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
</template>
<style scoped>
.menu p { padding: 8px 16px; }
.guest { gap: 8px; }
@media(max-width: 420px) {
  .brand { font-size: 17px; }
  .userbar { gap: 3px; }
  .userbar button { padding: 6px; }
}
</style>
