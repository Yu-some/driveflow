<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { currentFees, saveFees, saveStore, storeConfigError } from '../../../api/storeConfig'
import { hourText, storeCategories, storeCategoryLabel, useStores, type Store } from '../../../api/stores'

const { stores, reload, storeError } = useStores()
const city = ref('')
const storeId = ref<number | ''>('')
const keyword = ref('')
const editor = ref<HTMLFormElement>()
const cities = computed(() => {
  const counts = new Map<string, number>()
  for (const store of stores.value) counts.set(store.city, (counts.get(store.city) ?? 0) + 1)
  return Array.from(counts, ([name, count]) => ({ name, count }))
})
const cityStores = computed(() => stores.value.filter(store => !city.value || store.city === city.value))
const results = computed(() => {
  const text = keyword.value.trim().toLowerCase()
  return cityStores.value.filter(store =>
    (storeId.value === '' || store.id === storeId.value) &&
    [store.name, store.address, store.city, String(store.id)].some(field => (field ?? '').toLowerCase().includes(text)))
})
function selectCity(name: string) {
  city.value = name
  storeId.value = ''
  keyword.value = ''
}
watch(stores, () => {
  if (city.value && !cityStores.value.length) selectCity('')
  if (!cityStores.value.some(store => store.id === storeId.value)) storeId.value = ''
})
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
  if (editor.value && (editor.value.getBoundingClientRect().top < 0 || window.matchMedia('(max-width:850px)').matches)) {
    editor.value.scrollIntoView({ block: 'start' })
  }
  if (form.id === store.id) return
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
  <section class="wrap config">
    <div class="split heading">
      <h2>门店配置</h2>
      <button class="soft" :disabled="busy" @click="reload">刷新门店</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="note">{{ notice }}</p>
    <div class="layout">
      <form ref="editor" class="box editor" @submit.prevent="submit">
        <h3>{{ editing ? '编辑门店 #' + form.id : '新建门店' }}</h3>
        <div class="cols">
          <label>城市<small v-if="editing">（不可修改）</small>
            <input v-model.trim="form.city" maxlength="40" required :disabled="editing">
          </label>
          <label>门店名称 <input v-model.trim="form.name" maxlength="80" required></label>
          <label>联系电话 <input v-model.trim="form.phone" maxlength="24" required></label>
          <label>网点类型
            <select v-model="form.category">
              <option v-for="[code,label] in storeCategories" :key="code" :value="code">{{ label }}</option>
            </select>
          </label>
          <label class="wide">地址 <input v-model.trim="form.address" maxlength="160" required></label>
          <label>纬度（虚构坐标，可留空）<input v-model.number="form.latitude" type="number" min="-90" max="90" step="0.000001" placeholder="如 39.080000"></label>
          <label>经度（虚构坐标，可留空）<input v-model.number="form.longitude" type="number" min="-180" max="180" step="0.000001" placeholder="如 117.200000"></label>
        </div>
        <div class="row options">
          <label><input v-model="form.selfPickup" type="checkbox"> 支持自助取车</label>
          <label><input v-model="form.selfReturn" type="checkbox"> 支持自助还车</label>
        </div>
        <label>通用取还指引（公开展示，不写具体车位与订单信息）
          <textarea v-model.trim="form.directions" maxlength="500" rows="2" placeholder="例如：到店后前往前台旁的专属停车区，按指引验车。"></textarea>
        </label>
        <p class="note">经纬度需成对填写。留空时，门店仅在列表显示。既有门店默认人工办理。</p>
        <div class="cols hours">
          <label>开门时间 <input v-model.number="form.openHour" type="number" min="0" max="23" required></label>
          <label>关门时间 <input v-model.number="form.closeHour" type="number" min="1" max="24" required></label>
        </div>
        <div>
          <label>逐小时还车接待容量（{{ form.openHour }}–{{ form.closeHour }} 点）</label>
          <div class="capacity">
            <label v-for="i in form.capacities.length" :key="i">{{ hourText(form.openHour + i - 1) }}
              <input v-model.number="form.capacities[i - 1]" type="number" min="0" max="100" step="1" required>
            </label>
          </div>
        </div>
        <p class="note">容量改动若与未完成的还车预约冲突，保存会被拒绝，需先处理预约。</p>
        <div class="row">
          <button class="go" :disabled="busy">{{ busy ? '提交中…' : (editing ? '保存修改' : '创建门店') }}</button>
          <button v-if="editing" type="button" class="soft" :disabled="busy" @click="reset">取消编辑</button>
        </div>
      </form>
      <div class="side">
        <section class="box directory" aria-label="门店筛选">
          <div class="split">
            <h3>门店列表</h3>
            <span class="sub" role="status">显示 {{ results.length }} / {{ stores.length }} 家</span>
          </div>
          <div class="cities" role="group" aria-label="按城市筛选">
            <button :aria-pressed="!city" @click="selectCity('')">全部 <span>{{ stores.length }}</span></button>
            <button v-for="item in cities" :key="item.name" :aria-pressed="city === item.name"
              @click="selectCity(item.name)">{{ item.name }} <span>{{ item.count }}</span></button>
          </div>
          <div class="filters">
            <select v-model="storeId" aria-label="筛选门店" @change="keyword = ''">
              <option value="">全部门店</option>
              <option v-for="store in cityStores" :key="store.id" :value="store.id">{{ store.name }}</option>
            </select>
            <input v-model="keyword" type="search" placeholder="搜索门店名或地址" aria-label="搜索门店名或地址">
          </div>
          <p v-if="storeError" class="error" role="alert">{{ storeError }}</p>
          <div v-else-if="results.length" class="results">
            <button v-for="store in results" :key="store.id" class="store" :disabled="busy"
              :aria-pressed="store.id === form.id" @click="edit(store)">
              <span class="name">{{ store.name }} <small>#{{ store.id }}</small></span>
              <span class="meta">{{ store.city }} · {{ storeCategoryLabel(store.category) }} · {{ hourText(store.openHour) }}–{{ hourText(store.closeHour) }}
                <span v-if="store.selfPickup">自助取车</span> <span v-if="store.selfReturn">自助还车</span>
              </span>
              <span class="edit">{{ store.id === form.id ? '编辑中' : '编辑' }}</span>
            </button>
          </div>
          <p v-else-if="stores.length" class="empty">没有符合条件的门店 <button class="soft" @click="selectCity('')">清空筛选</button></p>
          <p v-else class="empty">暂无门店</p>
        </section>
        <form class="box" @submit.prevent="submitFees">
          <h3>异地还车服务费</h3>
          <div class="cols">
            <label>同城异店（元）<input v-model.number="fees.localFee" type="number" min="0" step="0.01" required></label>
            <label>跨城（元）<input v-model.number="fees.remoteFee" type="number" min="0" step="0.01" required></label>
          </div>
          <p class="note">发布后生成新版本，历史订单仍按原规则计算。服务费只收一次，不参与周末系数与长租折扣。</p>
          <button class="go" :disabled="feeBusy">{{ feeBusy ? '提交中…' : '发布服务费' }}</button>
        </form>
      </div>
    </div>
  </section>
</template>

<style scoped>
.config { max-width:1240px; padding-block:18px }
.heading { margin-bottom:14px }
.heading h2 { font-size:22px }
.config button { font-size:14px; padding:8px 14px }
.config h3 { font-size:17px }
.layout { display:grid; grid-template-columns:minmax(0,1.24fr) minmax(360px,1fr); gap:16px; align-items:start }
.side { display:grid; gap:16px; min-width:0 }
.box { padding:18px 20px; border-radius:12px }
.box > * + * { margin-top:12px }
.cols { gap:10px 14px }
.wide { grid-column:1/-1 }
.config input,.config select,.config textarea { min-height:36px; padding:6px 10px; font-size:14px }
.config label > * { margin-top:4px }
.config textarea { display:block; width:100%; border:1px solid #dbe3ed; border-radius:8px; font-family:inherit; resize:vertical }
.config input:disabled { background:#f4f7fb }
.options { gap:16px }
.options label { display:flex; align-items:center; gap:6px; cursor:pointer }
.options input[type="checkbox"] { width:16px; height:16px; min-height:0; padding:0; margin:0; accent-color:var(--blue) }
.config .note { font-size:13px; padding:8px 10px; line-height:1.55 }
.config > p { margin-bottom:12px }
.hours { border-top:1px solid var(--line); padding-top:12px }
.capacity { display:grid; grid-template-columns:repeat(auto-fit,minmax(76px,1fr)); gap:8px; margin-top:5px }
.capacity label { font-variant-numeric:tabular-nums }
.capacity input { padding-inline:7px }
.cities { display:flex; gap:6px; flex-wrap:wrap }
.cities button { background:#f2f5fa; color:#415571; padding:6px 12px; font-size:13px; overflow-wrap:anywhere }
.cities span { margin-left:3px; font-size:12px; opacity:.85 }
.cities button:hover { background:var(--soft) }
.cities button[aria-pressed=true] { background:var(--blue); color:white }
.filters { display:grid; grid-template-columns:minmax(0,2fr) minmax(0,3fr); gap:8px }
.results { max-height:460px; overflow-y:auto; padding:2px; margin-inline:-2px }
.results .store { width:100%; display:grid; grid-template-columns:minmax(0,1fr) auto; gap:4px 10px; align-items:center;
  padding:10px; text-align:left; border:1px solid transparent; border-bottom-color:var(--line); border-radius:0; overflow-wrap:anywhere }
.store:hover,.store[aria-pressed=true] { background:#f0f6ff; border-radius:9px; color:#075ace }
.store[aria-pressed=true] { border-color:#a9ccff; cursor:default }
.store:focus-visible { outline-offset:-3px }
.name small,.meta { color:var(--muted); font-size:12px; font-weight:400 }
.name small { margin-left:4px }
.meta { font-variant-numeric:tabular-nums }
.meta span { color:#087457 }
.edit { grid-area:1/2/3/3; font-size:13px; color:#075ecc }
.empty { text-align:center; padding:20px 0; font-size:14px }
@media(max-width:850px) {
  .layout { grid-template-columns:1fr }
  .side { display:contents }
  .directory { order:-1 }
  .results { max-height:250px }
}
@media(max-width:520px) {
  .box { padding:14px }
  .cols { gap:10px }
  .editor > .cols:first-of-type { grid-template-columns:1fr }
  .config input,.config select { padding-inline:6px }
}
</style>
