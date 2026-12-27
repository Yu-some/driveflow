<script setup lang="ts">
import type { Quote } from '../api/order'
const props = defineProps<{ quote: Quote, start: string }>()
function day(index: number) {
  const date = new Date(props.start + 'T00:00:00Z')
  date.setUTCDate(date.getUTCDate() + index)
  return date.toISOString().slice(5, 10)
}
</script>

<template>
  <div class="days">
    <span v-for="(amount, i) in quote.dailyAmounts" :key="i"><small>{{ day(i) }}</small>¥{{ amount }}</span>
  </div>
  <p>共 {{ quote.dailyAmounts.length }} 天　原价 ¥{{ quote.subtotal }}　优惠 ¥{{ quote.discount }}</p>
  <div class="bar entry"><strong>租金合计</strong><span class="money">¥{{ quote.total }}</span></div>
</template>
