<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import DriveIcon from './DriveIcon.vue'
import { earlyReturnRefund, orderError, type EarlyReturnRefund, type Order } from '../api/order'

const props = defineProps<{ order: Order }>()
const emit = defineEmits<{ updated: [] }>()
const result = ref<EarlyReturnRefund>()
const busy = ref(false)
const error = ref('')

const renting = computed(() => props.order.status === 'RENTING')
const refundApplied = computed(() => Number(props.order.earlyReturnRefund) > 0 || !!result.value?.applied)
const requested = computed(() => !!props.order.earlyRefundRequested || !!result.value?.requested)
const alreadyApplied = computed(() => refundApplied.value || requested.value)
const money = (amount: string) => '¥' + Number(amount).toFixed(2)
const recalculatedRent = computed(() => (Number(props.order.total) - Number(props.order.relocationFee)).toFixed(2))

async function submit() {
  if (busy.value || alreadyApplied.value) return
  busy.value = true
  error.value = ''
  try {
    result.value = await earlyReturnRefund(props.order.id)
    emit('updated')
  } catch (e) {
    error.value = orderError(e)
  } finally {
    busy.value = false
  }
}
watch(() => [props.order.id, props.order.status], () => { result.value = undefined; error.value = '' })
</script>

<template>
  <section class="panel early-return">
    <h3><DriveIcon name="coins" />提前还车退款</h3>
    <p class="sub">
      {{ renting ? '提前归还可按实际租期重新计算租金与保障费，差额在结算时原路退回。提交申请后，实际提前还车时会自动重算。' :
        '已提前归还？在门店确认结算前可申请按实际归还时刻重新计算，差额会原路退回。' }}
    </p>
    <template v-if="Number(order.earlyReturnRefund) > 0">
      <div class="charge"><span>原成交租金</span><b>{{ money(order.originalRentAmount || order.total) }}</b></div>
      <div class="charge"><span>提前归还重算租金</span><b>{{ money(recalculatedRent) }}</b></div>
      <div class="charge"><span>提前还车退款<small>结算时原路退回</small></span><b class="saving">− {{ money(order.earlyReturnRefund!) }}</b></div>
    </template>
    <template v-else-if="result && Number(result.refundAmount) > 0">
      <div class="charge"><span>原成交租金</span><b>{{ money(result.originalRentAmount) }}</b></div>
      <div class="charge"><span>{{ result.applied ? '重算后租金' : '按当前时刻测算租金' }}</span><b>{{ money(result.rentAmount) }}</b></div>
      <div class="charge"><span>{{ result.applied ? '提前还车退款' : '预计可退' }}<small>{{ result.applied ? '结算时原路退回' : '实际以归还时刻为准' }}</small></span><b class="saving">− {{ money(result.refundAmount) }}</b></div>
    </template>
    <p v-if="result" class="notice" role="status">{{ result.message }}</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <button v-if="!alreadyApplied" type="button" class="soft" :disabled="busy" @click="submit">{{ busy ? '正在计算…' : '申请提前还车退款' }}</button>
    <p v-else-if="refundApplied" class="sub">退款差额已计入收银台待退款；结算后会生成原路退款流水，失败可在资金流水中重试。</p>
    <p v-else class="sub">{{ renting ? '已登记申请，请在实际提前归还后再看按归还时刻计算的退款。' : '申请已登记，当前没有可退差额。' }}</p>
  </section>
</template>

<style scoped>
.early-return { margin-top: 14px; }
.early-return .sub { color: var(--muted); font-size: 13px; line-height: 1.6; }
.early-return .notice { padding: 10px 12px; border-radius: 8px; background: var(--soft, #eff6ff); color: #1659ba; margin: 10px 0; }
.early-return button { width: 100%; margin-top: 4px; }
</style>
