<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ payload: string }>()
const size = 33
const margin = 4
const side = size + margin * 2

// 仅绘制模拟付款图案，不把演示链接编码成可唤起支付应用的真实付款码。
function draw(payload: string) {
  let state = 2166136261
  for (let i = 0; i < payload.length; i++) {
    state = Math.imul(state ^ payload.charCodeAt(i), 16777619)
  }
  // 让整个会话内容影响每个格子，同一次会话在倒计时期间保持不变。
  function nextBit() {
    state = (state + 0x6d2b79f5) | 0
    let n = Math.imul(state ^ (state >>> 15), state | 1)
    n ^= n + Math.imul(n ^ (n >>> 7), n | 61)
    return n < 0
  }
  function dark(x: number, y: number) {
    const dx = Math.min(Math.abs(x - 3), Math.abs(x - (size - 4)))
    const dy = Math.min(Math.abs(y - 3), Math.abs(y - (size - 4)))
    const ring = Math.max(dx, dy)
    if (ring <= 4 && (x < 8 || y < 8)) return ring === 3 || ring <= 1
    if (x === 6 || y === 6) return (x + y) % 2 === 0
    const alignment = Math.max(Math.abs(x - (size - 7)), Math.abs(y - (size - 7)))
    if (alignment <= 2) return alignment !== 1
    return nextBit()
  }
  const parts: string[] = []
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      if (dark(x, y)) parts.push(`M${x + margin} ${y + margin}h1v1h-1z`)
    }
  }
  return parts.join('')
}
const path = computed(() => draw(props.payload))
</script>

<template>
  <svg class="payment-qr" :viewBox="`0 0 ${side} ${side}`" shape-rendering="crispEdges"
    role="img" aria-label="模拟付款二维码">
    <rect width="100%" height="100%" fill="#fff" />
    <path :d="path" fill="#000" />
  </svg>
</template>

<style scoped>
.payment-qr { display: block; width: min(205px, 62vw, 100%); height: auto; aspect-ratio: 1; background: #fff; }
</style>
