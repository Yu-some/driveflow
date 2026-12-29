<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { currentFees, saveFees, saveStore, storeConfigError } from '../../../api/storeConfig'
import { hourText, storeCategories, storeCategoryLabel, useStores, type Store } from '../../../api/stores'

const { stores, reload } = useStores()
const error = ref('')
const notice = ref('')
const busy = ref(false)
const feeBusy = ref(false)

const emptyForm = () => ({
  id: undefined as number | undefined, city: '', name: '', address: '', phone: '',
  openHour: 9, closeHour: 18, capacities: [3, 3, 3, 3, 3, 3, 3, 3, 3],
  category: 'CITY' as 'CITY' | 'AIRPORT' | 'RAILWAY', latitude: null as number | null,
  longitude: null as number | null, selfPickup: false, selfReturn: false, directions: '',
})
const form = reactive(emptyForm())
const editing = ref(false)

function resize() {
  const hours = Math.max(0, form.closeHour - form.openHour)
  const next = form.capacities.slice(0, hours)
  while (next.length < hours) next.push(3)
  form.capacities = next
}
watch(() => [form.openHour, form.closeHour], resize)

function edit(store: Store) {
  Object.assign(form, {
    id: store.id, city: store.city, name: store.name, address: store.address, phone: store.phone,
    openHour: store.openHour, closeHour: store.closeHour,
    capacities: store.capacities.slice(0, Math.max(0, store.closeHour - store.openHour)),
    category: store.category || 'CITY', latitude: store.latitude ?? null, longitude: store.longitude ?? null,
    selfPickup: !!store.selfPickup, selfReturn: !!store.selfReturn, directions: store.directions || '',
  })
  editing.value = true
  error.value = ''
  notice.value = ''
}
function reset() {
  Object.assign(form, emptyForm())
  editing.value = false
}

async function submit() {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const wasEditing = editing.value
    const numberOrNull = (v: number | string | null) =>
      v === null || v === '' ? null : Number(v)
    await saveStore({ ...form, latitude: numberOrNull(form.latitude as number | string | null),
      longitude: numberOrNull(form.longitude as number | string | null) })
    notice.value = wasEditing ? '门店已更新。' : '门店已创建。'
    reset()
    await reload()
  } catch (e) { error.value = storeConfigError(e) } finally { busy.value = false }
}

const fees = reactive<{ localFee: number | string; remoteFee: number | string }>({ localFee: 50, remoteFee: 200 })
onMounted(async () => {
  try {
    const data = await currentFees()
    fees.localFee = data.localFee
    fees.remoteFee = data.remoteFee
  } catch { /* 尚未发布异地费时保留默认值 */ }
})

async function submitFees() {
  feeBusy.value = true
  error.value = ''
  notice.value = ''
  try {
    await saveFees({ localFee: fees.localFee, remoteFee: fees.remoteFee })
    notice.value = '异地服务费已发布新版本。'
  } catch (e) { error.value = storeConfigError(e) } finally { feeBusy.value = false }
}
</script>

<template>
  <section>
    <div class="row">
      <h2>门店配置</h2>
      <button class="soft" :disabled="busy" @click="reload">刷新门店</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="note">{{ notice }}</p>
    <div class="two">
      <form class="box" @submit.prevent="submit">
        <h3>{{ editing ? '编辑门店 #' + form.id : '新建门店' }}</h3>
        <div class="cols">
          <label>城市
            <input v-model.trim="form.city" maxlength="40" required :disabled="editing">
            <small v-if="editing" class="sub">已有门店不可修改城市</small>
          </label>
          <label>门店名称 <input v-model.trim="form.name" maxlength="80" required></label>
          <label>地址 <input v-model.trim="form.address" maxlength="160" required></label>
          <label>联系电话 <input v-model.trim="form.phone" maxlength="24" required></label>
          <label>网点类型
            <select v-model="form.category">
              <option v-for="[code,label] in storeCategories" :key="code" :value="code">{{ label }}</option>
            </select>
          </label>
          <label>纬度（虚构坐标，可留空）<input v-model.number="form.latitude" type="number" min="-90" max="90" step="0.000001" placeholder="如 39.080000"></label>
          <label>经度（虚构坐标，可留空）<input v-model.number="form.longitude" type="number" min="-180" max="180" step="0.000001" placeholder="如 117.200000"></label>
        </div>
        <div class="row">
          <label><input v-model="form.selfPickup" type="checkbox"> 支持自助取车</label>
          <label><input v-model="form.selfReturn" type="checkbox"> 支持自助还车</label>
        </div>
        <label>通用取还指引（公开展示，不写具体车位与订单信息）
          <textarea v-model.trim="form.directions" maxlength="500" rows="2" placeholder="例如：到店后前往前台旁的专属停车区，按指引验车。"></textarea>
        </label>
        <p class="note">经纬度须成对填写；未配置坐标的门店仍可在列表中选店，只是不显示在地图上。既有门店默认人工办理。</p>
        <div class="row">
          <label>开门时间 <input v-model.number="form.openHour" type="number" min="0" max="23" required class="short"></label>
          <label>关门时间 <input v-model.number="form.closeHour" type="number" min="1" max="24" required class="short"></label>
        </div>
        <div>
          <label>逐小时还车接待容量（{{ form.openHour }}–{{ form.closeHour }} 点）</label>
          <div v-for="i in form.capacities.length" :key="i" class="row">
            <span class="sub">{{ hourText(form.openHour + i - 1) }}</span>
            <input v-model.number="form.capacities[i - 1]" type="number" min="0" max="100" step="1" required class="short">
          </div>
        </div>
        <p class="note">容量改动若与未完成的还车预约冲突，保存会被拒绝，需先处理预约。</p>
        <div class="row">
          <button class="go" :disabled="busy">{{ busy ? '提交中…' : (editing ? '保存修改' : '创建门店') }}</button>
          <button v-if="editing" type="button" class="soft" @click="reset">取消编辑</button>
        </div>
      </form>
      <section class="box">
        <h3>门店列表（{{ stores.length }}）</h3>
        <table>
          <thead><tr><th>编号</th><th>城市</th><th>名称</th><th>类型 / 能力</th><th>营业时段</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="s in stores" :key="s.id">
              <td>{{ s.id }}</td>
              <td>{{ s.city }}</td>
              <td>{{ s.name }}</td>
              <td>{{ storeCategoryLabel(s.category) }}<small v-if="s.selfPickup || s.selfReturn" class="sub"> · {{ s.selfPickup ? '自助取' : '' }}{{ s.selfPickup && s.selfReturn ? '/' : '' }}{{ s.selfReturn ? '自助还' : '' }}</small></td>
              <td>{{ hourText(s.openHour) }}–{{ hourText(s.closeHour) }}</td>
              <td><button type="button" class="soft" @click="edit(s)">编辑</button></td>
            </tr>
            <tr v-if="!stores.length"><td colspan="6">暂无门店</td></tr>
          </tbody>
        </table>
      </section>
    </div>
    <form class="box" @submit.prevent="submitFees">
      <h3>异地还车服务费</h3>
      <div class="row">
        <label>同城异店（元）<input v-model.number="fees.localFee" type="number" min="0" step="0.01" required class="short"></label>
        <label>跨城（元）<input v-model.number="fees.remoteFee" type="number" min="0" step="0.01" required class="short"></label>
      </div>
      <p class="note">发布只追加版本，历史订单仍按原规则复算；服务费只加一次，不参与周末系数与长租折扣。</p>
      <button class="go" :disabled="feeBusy">{{ feeBusy ? '提交中…' : '发布服务费' }}</button>
    </form>
  </section>
</template>

<style scoped>
.short { width: 96px; }
</style>
