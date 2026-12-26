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
      <RouterLink v-if="session.user?.role === 'ADMIN'" to="/admin">门店工作台</RouterLink>
    </nav>
    <ServiceStatus :key="$route.path" :admin="!!$route.meta.admin" />
    <button class="logout" :disabled="busy" @click="exit">退出登录</button>
  </header>
  <div class="workspace">
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <RouterView />
  </div>
</template>
