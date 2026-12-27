<script setup lang="ts">
import { ref } from 'vue'
import BrandMark from '../components/BrandMark.vue'
import ServiceStatus from '../components/ServiceStatus.vue'
import { useSession } from '../stores/session'

const session = useSession()
const error = ref('')
const busy = ref(false)
async function exit() {
  busy.value = true
  try {
    await session.signOut()
  } catch {
    error.value = '退出失败，请检查连接后重试'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <header>
    <BrandMark />
    <nav>
      <RouterLink to="/portal">租车首页</RouterLink>
      <RouterLink to="/portal/book">预约用车</RouterLink>
      <RouterLink v-if="session.user?.role === 'USER'" to="/portal/orders">我的订单</RouterLink>
      <RouterLink v-if="session.user?.role === 'ADMIN'" to="/admin">门店工作台</RouterLink>
      <RouterLink v-if="session.user?.role === 'ADMIN'" to="/admin/orders">订单管理</RouterLink>
      <RouterLink v-if="session.user?.role === 'ADMIN'" to="/admin/tasks">审批待办</RouterLink>
    </nav>
    <ServiceStatus :key="$route.path" :admin="!!$route.meta.admin" />
    <button class="logout" :disabled="busy" @click="exit">退出登录</button>
  </header>
  <div class="workspace">
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <RouterView />
  </div>
</template>

<style scoped>
nav { flex-wrap: wrap; row-gap: 0; }
</style>
