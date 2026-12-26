<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { health } from '../api/session'

const props = defineProps<{ admin?: boolean }>()
const state = ref('checking')
async function check() {
  state.value = 'checking'
  try {
    state.value = (await health(props.admin)).status === 'UP' ? 'online' : 'offline'
  } catch {
    state.value = 'offline'
  }
}
onMounted(check)
</script>

<template>
  <button class="status" :class="state" :disabled="state === 'checking'" title="重新检测服务状态" @click="check">
    <i />{{ state === 'online' ? '服务在线' : state === 'offline' ? '连接失败 · 重试' : '正在连接' }}
  </button>
</template>
