<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import DriverLicensePanel from '../../../components/DriverLicensePanel.vue'

const route = useRoute()
const booking = computed(() => {
  const path = route.query.return
  return typeof path === 'string' && path.split('?')[0] === '/portal/book' ? path : ''
})
</script>
<template>
  <div class="wrap license-page">
    <div class="split title">
      <RouterLink class="soft" to="/portal/profile">← 返回个人资料</RouterLink>
      <RouterLink v-if="booking" class="go" :to="booking">返回预约并刷新</RouterLink>
    </div>
    <DriverLicensePanel :allow-update="!!booking && route.query.licenseUpdate === '1'" />
  </div>
</template>
<style scoped>
.license-page { max-width:960px }
a { padding:8px 14px; border-radius:9px; text-decoration:none; font-weight:600 }
</style>
