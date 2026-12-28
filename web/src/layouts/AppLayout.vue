<script setup lang="ts">
import { ref, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import BrandMark from '../components/BrandMark.vue'
import DriveIcon from '../components/DriveIcon.vue'
import ServiceStatus from '../components/ServiceStatus.vue'
import { useSession } from '../stores/session'
import { request } from '../api/client'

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
const adminLinks = [['业务工作台', '/admin'], ['审批任务', '/admin/tasks'], ['订单管理', '/admin/orders'], ['经营大屏', '/admin/dashboard']]
async function exit() {
  busy.value = true
  try { await session.signOut() }
  catch { error.value = '退出失败，请检查连接后重试' }
  finally { busy.value = false }
}
async function checkInbox() {
  if (route.meta.admin || !session.user) return
  try { unread.value = (await request<{total:number}>('/messages?unread=true&size=1')).total > 0 }
  catch { unread.value = false }
}
watch(() => route.fullPath, () => {
  if (menu.value) menu.value.open = false
  void checkInbox()
}, { immediate: true })
const timer = window.setInterval(checkInbox, 5000)
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <header>
    <nav class="wrap">
      <button class="brand" @click="router.push(route.meta.admin ? '/admin' : '/portal')"><BrandMark /></button>
      <div class="navlinks">
        <button v-for="[name, path] in route.meta.admin ? adminLinks : links" :key="path"
          :class="{ active: route.path === path || (route.path === '/portal/book' && path === '/portal/vehicles') }"
          @click="router.push(path)">{{ name }}</button>
      </div>
      <div v-if="route.meta.admin" class="userbar">
        <button class="line" @click="router.push('/portal')">切换至用户端</button>
        <button :disabled="busy" @click="exit">退出</button>
      </div>
      <div v-else class="userbar">
        <button aria-label="站内消息" class="bell" @click="router.push('/portal/messages')">
          <DriveIcon name="bell" /><i v-if="unread" />
        </button>
        <details ref="menu" class="account" @keydown.esc="menu!.open = false" @focusout="e => {
          if (!menu?.contains(e.relatedTarget as Node)) menu!.open = false
        }">
          <summary><span class="avatar"><DriveIcon name="person" /></span>个人中心<DriveIcon name="down" /></summary>
          <div class="menu">
            <p class="sub">{{ session.user?.nickname }}</p>
            <button @click="router.push('/portal/orders')"><DriveIcon name="order" />我的订单</button>
            <button @click="router.push('/portal/vehicles?saved=1')"><DriveIcon name="heart" />我的收藏</button>
            <button v-if="session.user?.role === 'ADMIN'" @click="router.push('/admin')">门店工作台</button>
            <button :disabled="busy" @click="exit">退出登录</button>
          </div>
        </details>
      </div>
    </nav>
  </header>
  <main>
    <p v-if="error" class="wrap error" role="alert">{{ error }}</p>
    <RouterView />
  </main>
  <footer class="wrap sub split">
    <span>驭途出行　·　天津中心店</span>
    <div>
      <button v-if="!route.meta.admin" @click="router.push('/portal/orders')">我的订单</button>
      <ServiceStatus :key="route.path" :admin="!!route.meta.admin" />
    </div>
  </footer>
</template>
<style scoped>
.menu p { padding: 8px 16px; }
@media(max-width: 420px) {
  .brand { font-size: 17px; }
  .userbar { gap: 3px; }
  .userbar button { padding: 6px; }
}
</style>
