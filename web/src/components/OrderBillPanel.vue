<script setup lang="ts">
import { ref, watch } from 'vue'
import type { Order } from '../api/order'
import { contractPdf } from '../api/order'
import { billPdf } from '../api/settlement'

const props = defineProps<{ order: Order }>()
const error = ref('')
const busy = ref(false)

function save(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url; a.download = name; a.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
async function bill() {
  if (busy.value) return
  busy.value = true; error.value = ''
  try { save(await billPdf(props.order.id), `bill-${props.order.orderNo}.pdf`) }
  catch (e) { error.value = e instanceof Error ? e.message : '账单下载失败' }
  finally { busy.value = false }
}
async function contract() {
  if (busy.value) return
  busy.value = true; error.value = ''
  try { save(await contractPdf(props.order.id), `contract-${props.order.orderNo}.pdf`) }
  catch (e) { error.value = e instanceof Error ? e.message : '合同下载失败' }
  finally { busy.value = false }
}
watch(() => props.order.id, () => { error.value = '' })
</script>

<template>
  <section class="panel bill-panel">
    <h3>账单与合同</h3>
    <div class="charge"><span>{{ Number(order.earlyReturnRefund) > 0 ? '重算后租金 + 异地费' : '成交租金 + 异地费' }}</span><b>¥{{ order.total }}</b></div>
    <div v-if="order.overdueAmount" class="charge"><span>冻结补收（超时等）</span><b>¥{{ order.overdueAmount }}</b></div>
    <div v-if="Number(order.earlyReturnRefund) > 0" class="charge">
      <span>提前还车退款<small>原租金 ¥{{ order.originalRentAmount }}，结算时原路退回</small></span>
      <b class="saving">− ¥{{ order.earlyReturnRefund }}</b>
    </div>
    <div class="row-actions">
      <button type="button" class="soft" :disabled="busy" @click="bill">下载账单 PDF</button>
      <button type="button" class="soft" :disabled="busy" @click="contract">下载租赁单 PDF</button>
    </div>
    <p class="sub">账单为模拟文件：应收 = 重算后租金 + 异地费 + 冻结补收；提前还车退款经用户申请按实际租期重算，结算时原路退回。押金与租后扣款单列，不计入租金营收。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.bill-panel { margin-top: 14px; }
.row-actions { display: flex; flex-wrap: wrap; gap: 8px; margin: 10px 0; }
.sub { color: var(--muted); font-size: 13px; }
</style>
