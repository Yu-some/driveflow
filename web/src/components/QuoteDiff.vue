<script setup lang="ts">
import { computed } from 'vue'
import type { ChangeQuote } from '../api/pricing'

const props = defineProps<{ change: ChangeQuote, title?: string }>()
const isExtend = computed(() => props.change.kind === 'EXTEND')
const deltaNumber = computed(() => Number(props.change.delta))
const until = computed(() => {
  const d = new Date(props.change.validUntil)
  return Number.isNaN(d.getTime()) ? props.change.validUntil : d.toLocaleString('zh-CN', { hour12: false })
})
const signed = (v: string) => {
  const n = Number(v)
  return n > 0 ? '+' + n.toFixed(2) : n.toFixed(2)
}
</script>

<template>
  <section class="quote-diff">
    <div class="split">
      <h3>{{ title || (isExtend ? '续租差价' : '改单差价') }}</h3>
      <span class="sub">计价版本 V{{ change.ruleVersion }} · 报价有效至 {{ until }}</span>
    </div>
    <p class="sub">{{ isExtend ? '续租只对新增时段报价：沿用原方案与单价，不重复收取整备费和原异地费。' : '按替代行程重新试算，保留所选保障方案；原价取自已保存的成交快照。' }}</p>
    <table>
      <thead><tr><th>费用项</th><th>原价</th><th>{{ isExtend ? '续租新增' : '新价' }}</th><th>增减</th></tr></thead>
      <tbody>
        <tr v-for="line in change.lines" :key="line.code">
          <td>{{ line.label }}</td>
          <td>¥{{ line.before }}</td>
          <td>¥{{ line.after }}</td>
          <td :class="{ saving: Number(line.delta) < 0 }">{{ signed(line.delta) }}</td>
        </tr>
        <tr v-if="!change.lines.length"><td colspan="4">新旧费用一致，无增减项。</td></tr>
      </tbody>
    </table>
    <div class="totals">
      <div class="split"><span>原应付</span><strong>¥{{ change.original.payable || change.original.total }}</strong></div>
      <div v-if="isExtend" class="split"><span>续租新增应付</span><strong>¥{{ change.next.payable || change.next.total }}</strong></div>
      <div class="split"><span>{{ isExtend ? '续租后应付合计' : '新应付' }}</span><strong>¥{{ change.newTotal }}</strong></div>
      <div class="split delta"><span>本次差价</span>
        <strong :class="{ saving: deltaNumber < 0 }">{{ deltaNumber > 0 ? '需补款' : deltaNumber < 0 ? '应退款' : '无需补退' }} ¥{{ Math.abs(deltaNumber).toFixed(2) }}</strong>
      </div>
    </div>
    <p class="note">差价以服务端审批时锁内复核为准；订单版本、价格、库存或申请内容变化后须重新试算并确认。</p>
  </section>
</template>

<style scoped>
.quote-diff table { width: 100%; border-collapse: collapse; margin: 10px 0; }
.quote-diff th, .quote-diff td { text-align: right; padding: 6px 8px; border-bottom: 1px solid #eef2f7; }
.quote-diff th:first-child, .quote-diff td:first-child { text-align: left; }
.quote-diff .totals { max-width: 420px; margin-left: auto; }
.quote-diff .delta { font-size: 16px; margin-top: 6px; }
.saving { color: #15803d; }
</style>
