<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { request } from '../api/client'
import { today } from '../api/vehicle'
import { orderWriter, orderError, type Order } from '../api/order'
import { useStores, appointmentLabels, hourText } from '../api/stores'

const props = defineProps<{ order: Order, admin: boolean }>()
const emit = defineEmits<{ updated: [] }>()
type SlotOptions = { fee: string, slots: { hour: number, remaining: number, estimatedOverdue: string }[] }
const { stores, name, storeError } = useStores()
const item = computed(() => props.order.appointment)
const active = computed(() => ['APPROVED', 'PENDING'].includes(item.value?.status || ''))
const storeId = ref(item.value?.storeId ?? props.order.returnStoreId)
const date = ref([today(), item.value?.appointmentDate || props.order.endDate].sort()[1])
const hour = ref<number>()
const abnormal = ref(item.value?.abnormal ?? false)
const note = ref(item.value?.note || '')
const editing = ref(false)
const busy = ref(false)
const error = ref('')
const options = ref<SlotOptions>()
const store = computed(() => stores.value.find(s => s.id === storeId.value))
const path = '/orders/' + props.order.id
const write = orderWriter()
watch([storeId, date, editing], async (_, __, invalidate) => {
  let current = true
  invalidate(() => { current = false })
  error.value = ''
  hour.value = undefined
  options.value = undefined
  if (!editing.value || !date.value) return
  try {
    const data = await request<SlotOptions>(
      path + '/return-slots?storeId=' + storeId.value + '&date=' + date.value)
    if (current) {
      options.value = data
      const available = data.slots.filter(slot => slot.remaining > 0)
      if (available.length === 1) hour.value = available[0].hour
    }
  } catch (e) { if (current) error.value = orderError(e) }
})
async function save(cancel = false) {
  if (busy.value || (cancel && !confirm('撤销还车预约？约定门店和租期保持不变。'))) return
  busy.value = true
  error.value = ''
  try {
    if (cancel) await write(path + '/return-appointments/' + item.value?.id + '/cancel', {})
    else await write(path + '/return-appointments', { storeId: storeId.value, date: date.value,
      hour: hour.value, abnormal: abnormal.value, note: note.value, fee: options.value?.fee, previousId: item.value?.id })
    emit('updated')
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <div class="return-booking">
    <div class="split">
      <strong>还车预约 · {{ item ? appointmentLabels[item.status] : '未预约' }}</strong>
      <button v-if="!admin && !editing" class="go" @click="editing = true">{{ active ? '修改预约' : '预约还车' }}</button>
    </div>
    <p v-if="item">{{ name(item.storeId) }}　{{ item.appointmentDate }}　{{ hourText(item.startHour) }} – {{ hourText(item.startHour + 1) }}
      <br>{{ item.abnormal ? '车辆异常' : '车辆正常' }}　{{ item.note }}　{{ item.reason }}</p>
    <button v-if="!admin && active && !editing" class="soft" :disabled="busy" @click="save(true)">撤销时段</button>
    <form v-if="editing" @submit.prevent="save()">
      <div class="cols">
        <label>还车门店<select v-model="storeId" required>
          <option v-for="s in stores" :key="s.id" :value="s.id">{{ s.city }} · {{ s.name }}</option>
        </select></label>
        <label>到店日期<input v-model="date" type="date" :min="today()" required></label>
      </div>
      <small v-if="store">{{ store.address }}　{{ store.phone }}</small>
      <template v-if="options">
        <div class="slots">
          <button v-for="slot in options.slots" :key="slot.hour" type="button"
            :class="hour === slot.hour ? 'go' : 'soft'" :disabled="slot.remaining < 1" @click="hour = slot.hour">
            {{ hourText(slot.hour) }}–{{ hourText(slot.hour + 1) }} · {{ slot.remaining ? '余 ' + slot.remaining : '已满' }}
            <small v-if="Number(slot.estimatedOverdue) > 0"> · 预计逾期费 ¥{{ slot.estimatedOverdue }}</small>
          </button>
        </div>
        <p v-if="options.slots.length && hour == null" class="sub">请先点击上方一个有余量的时段，再提交预约。</p>
        <p v-if="!options.slots.length">当天无可选时段，请换一天。</p>
        <label>车辆情况<select v-model="abnormal"><option :value="false">正常</option><option :value="true">存在异常</option></select></label>
        <label>补充说明<textarea v-model="note" maxlength="300" rows="2" placeholder="可填写损伤、故障或到店说明" /></label>
        <p>异地服务费 ¥{{ order.relocationFee }} → ¥{{ options.fee }}，审核通过后生效。改约审核期间保留已批准的原时段，通过后才释放。</p>
        <p :class="{ warning: date > order.endDate }">合同截止 {{ new Date(order.endAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }}。预约不延长租期，延期请先续租。提前归还可在下方申请提前还车退款，按实际租期重算；已逾期请尽快还车，费用按有效归还时间计算。</p>
      </template>
      <div class="split">
        <button type="button" class="soft" :disabled="busy" @click="editing = false">返回</button>
        <button class="go" :disabled="busy || hour == null || !options">确认费用并提交</button>
      </div>
    </form>
    <p v-if="error || storeError" role="alert" class="error">{{ error || storeError }}</p>
  </div>
</template>
<style scoped>
.return-booking { margin-top:20px; padding:18px; background:#f3f8ff; border-radius:14px; }
.return-booking form { display:grid; gap:14px; margin-top:12px; }
.slots { display:flex; gap:8px; flex-wrap:wrap; }
.slots button { padding:8px 12px; font-size:13px; }
.return-booking p { margin:10px 0; overflow-wrap:anywhere; }
</style>
