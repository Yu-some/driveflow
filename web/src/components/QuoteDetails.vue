<script setup lang="ts">
import type { Quote, QuoteItem } from '../api/pricing'
import { plus } from '../api/vehicle'
defineProps<{ quote: Quote, start: string }>()
const saved = (item: QuoteItem) => item.amount.startsWith('-')
const shown = (item: QuoteItem) => item.amount.replace(/^-/, '')
</script>
<template>
  <template v-if="quote.items?.length">
    <div v-for="item in quote.items" :key="item.code" class="split item">
      <span>{{ item.label }}<small v-if="Number(item.quantity) > 1" class="sub"> × {{ item.quantity }}</small></span>
      <strong :class="{ saving: saved(item) }">{{ saved(item) ? '− ' : '' }}¥{{ shown(item) }}</strong>
    </div>
  </template>
  <template v-else>
    <div class="split">日租合计 · {{ quote.dailyAmounts.length }} 天<strong>¥{{ quote.subtotal }}</strong></div>
    <div class="split">长租优惠 · {{ Number(quote.rate) * 100 }}%<strong>− ¥{{ quote.discount }}</strong></div>
    <div class="split">异地还车费<strong>¥{{ quote.relocationFee || '0.00' }}</strong></div>
  </template>
  <details><summary>逐日明细 · 计价版本 V{{ quote.ruleVersion }}</summary>
    <div v-for="(amount,i) in quote.dailyAmounts" :key="i" class="split">{{ plus(start,i) }}<strong>¥{{ amount }}</strong></div>
  </details>
  <p v-if="quote.protectionTerms" class="note">{{ quote.protectionPlan }}：{{ quote.protectionTerms }}</p>
  <div v-if="quote.deposit" class="split">押金（单列，不计入合计）<strong>¥{{ quote.deposit }}</strong></div>
  <hr>
  <div class="split">预计合计<strong class="price">¥{{ quote.payable || quote.total }}</strong></div>
</template>
<style scoped>
details .split { margin-top: 8px; }
.item small { color: #6b7a90; font-weight: 400; }
</style>
