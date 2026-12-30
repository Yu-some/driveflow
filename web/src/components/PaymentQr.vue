<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ payload: string, channel?: string }>()
const N = 25

function seedOf(text: string) {
  let hash = 2166136261
  for (let i = 0; i < text.length; i++) {
    hash ^= text.charCodeAt(i)
    hash = Math.imul(hash, 16777619)
  }
  return hash >>> 0
}

const seed = computed(() => seedOf(props.payload))
const inFinder = (x: number, y: number) => {
  for (const [ox, oy] of [[0, 0], [N - 7, 0], [0, N - 7]]) {
    if (x >= ox && x < ox + 7 && y >= oy && y < oy + 7) return true
  }
  return false
}
const finderCell = (x: number, y: number) => {
  for (const [ox, oy] of [[0, 0], [N - 7, 0], [0, N - 7]]) {
    if (x >= ox && x < ox + 7 && y >= oy && y < oy + 7) {
      const dx = x - ox, dy = y - oy
      if (dx === 0 || dx === 6 || dy === 0 || dy === 6) return true
      return dx >= 2 && dx <= 4 && dy >= 2 && dy <= 4
    }
  }
  return false
}
const isDark = (x: number, y: number) => {
  if (inFinder(x, y)) return finderCell(x, y)
  // 留出一圈白色分隔，避免模拟图形与定位块粘连。
  if ((x >= 7 && x <= 8 && y <= 7) || (y >= 7 && y <= 8 && x <= 7)
    || (x >= N - 9 && x <= N - 8 && y <= 7) || (y >= 7 && y <= 8 && x >= N - 8)
    || (x >= 7 && x <= 8 && y >= N - 8) || (y >= N - 9 && y <= N - 8 && x <= 7)) return false
  let v = (Math.imul(x + 1, 73856093) ^ Math.imul(y + 1, 19349663) ^ seed.value) >>> 0
  v ^= v >>> 13
  v = Math.imul(v, 1274126177) >>> 0
  return (v & 1) === 1
}
const path = computed(() => {
  const parts: string[] = []
  for (let y = 0; y < N; y++) for (let x = 0; x < N; x++) if (isDark(x, y)) {
    parts.push(`M${x + 2} ${y + 2}h1v1h-1z`)
  }
  return parts.join('')
})
const ink = computed(() => {
  if (props.channel === 'ALIPAY') return '#1668c7'
  if (props.channel === 'UNIONPAY') return '#b4232a'
  if (props.channel === 'WECHAT') return '#168a4b'
  return '#111827'
})
</script>

<template>
  <svg class="payment-qr" viewBox="0 0 29 29" role="img" aria-label="模拟付款二维码">
    <rect width="29" height="29" rx="1.5" fill="#ffffff" />
    <path :d="path" :fill="ink" />
  </svg>
</template>

<style scoped>
.payment-qr { display: block; width: min(210px, 62vw); height: auto; aspect-ratio: 1; padding: 8px; box-sizing: border-box;
  border: 1px solid var(--line, #e5e7eb); border-radius: 12px; background: #fff; }
</style>
