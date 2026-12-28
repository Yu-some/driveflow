<script setup lang="ts">
import type { Quote } from '../api/order'
import { plus } from '../api/vehicle'
defineProps<{ quote: Quote, start: string }>()
</script>
<template>
  <div class="split">日租合计 · {{ quote.dailyAmounts.length }} 天<strong>¥{{ quote.subtotal }}</strong></div>
  <div class="split">长租优惠 · {{ Number(quote.rate) * 100 }}%<strong>− ¥{{ quote.discount }}</strong></div>
  <details><summary>逐日明细 · 计价版本 V{{ quote.ruleVersion }}</summary>
    <div v-for="(amount,i) in quote.dailyAmounts" :key="i" class="split">{{ plus(start,i) }}<strong>¥{{ amount }}</strong></div>
  </details>
  <div class="split">异地还车费<strong>¥{{ quote.relocationFee || '0.00' }}</strong></div>
  <hr>
  <div class="split">预计合计<strong class="price">¥{{ quote.total }}</strong></div>
</template>
<style scoped>
details .split { margin-top: 8px; }
</style>
