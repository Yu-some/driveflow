<script setup lang="ts">
import type { ChangeLine } from '../api/pricing'

defineProps<{ lines: ChangeLine[] }>()
const signed = (v: string) => {
  const n = Number(v)
  return n > 0 ? '+' + n.toFixed(2) : n.toFixed(2)
}
</script>

<template>
  <section class="quote-diff">
    <table v-if="lines.length">
      <caption>费用调整明细</caption>
      <thead><tr><th>费用项</th><th>原金额</th><th>新金额</th><th>增减</th></tr></thead>
      <tbody>
        <tr v-for="line in lines" :key="line.code">
          <td>{{ line.label }}</td>
          <td>¥{{ line.before }}</td>
          <td>¥{{ line.after }}</td>
          <td :class="{ saving: Number(line.delta) < 0 }">{{ signed(line.delta) }}</td>
        </tr>
      </tbody>
    </table>
    <p v-else class="sub">费用明细没有变化。</p>
  </section>
</template>

<style scoped>
.quote-diff table { width: 100%; border-collapse: collapse; margin: 10px 0; }
.quote-diff th, .quote-diff td { text-align: right; padding: 6px 8px; border-bottom: 1px solid #eef2f7; }
.quote-diff th:first-child, .quote-diff td:first-child { text-align: left; }
.quote-diff caption { text-align: left; font-weight: 600; }
.saving { color: #15803d; }
</style>
