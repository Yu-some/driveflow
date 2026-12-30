<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  distanceKm, hasCoords, hourText, navigationUrl, storeAvailability, storeCategories, storeCategoryLabel, type Store,
} from '../api/stores'

const props = defineProps<{
  stores: Store[]; pickup: string; destination: string
  startAt: string; endAt: string
}>()
const emit = defineEmits<{
  'update:pickup': [value: string]
  'update:destination': [value: string]
}>()

const target = ref<'pickup' | 'return'>('pickup')
const city = ref('')
const cities = computed(() => [...new Set(props.stores.map(s => s.city))])
const selectedId = computed(() => target.value === 'pickup' ? props.pickup : props.destination)
watch([target, selectedId, () => props.stores], () => {
  city.value = props.stores.find(s => String(s.id) === selectedId.value)?.city ?? ''
}, { immediate:true })
const category = ref('')
const onlySelf = ref(false)
const showMap = ref(true)
const position = ref<{ latitude: number; longitude: number } | null>(null)
const locating = ref(false)
const geoNote = ref('')
const counts = ref<Record<number, number>>({})
const countNote = ref('')
let countSeq = 0
watch(() => [props.startAt, props.endAt, props.destination], async () => {
  const seq = ++countSeq
  counts.value = {}
  countNote.value = ''
  if (!Number.isFinite(Date.parse(props.startAt)) || !Number.isFinite(Date.parse(props.endAt)) || props.endAt <= props.startAt) return
  try {
    const data = await storeAvailability({
      startAt: props.startAt, endAt: props.endAt,
      returnStoreId: props.destination || undefined,
    })
    if (seq === countSeq) counts.value = Object.fromEntries(data.map(item => [item.storeId, item.availableCars]))
  } catch {
    if (seq === countSeq) { counts.value = {}; countNote.value = '当前可租数量暂不可用，不影响列表选店与报价。' }
  }
}, { immediate: true })

function locate() {
  geoNote.value = ''
  if (!navigator.geolocation) { geoNote.value = '当前浏览器不支持定位，已保留列表选店。'; return }
  locating.value = true
  navigator.geolocation.getCurrentPosition(pos => {
    position.value = { latitude: pos.coords.latitude, longitude: pos.coords.longitude }
    locating.value = false
  }, () => {
    geoNote.value = '未获得定位授权或定位失败，可在下方按城市、名称继续选店。'
    locating.value = false
  }, { enableHighAccuracy: false, timeout: 6000, maximumAge: 300000 })
}
function clearLocation() { position.value = null; geoNote.value = '' }
const distance = (s: Store) => position.value && hasCoords(s)
  ? distanceKm(position.value.latitude, position.value.longitude, s.latitude as number, s.longitude as number)
  : null
const distanceText = (s: Store) => {
  const km = distance(s)
  return km === null ? '' : km < 1 ? `约 ${Math.round(km * 1000)} m` : `约 ${km.toFixed(1)} km`
}

const filtered = computed(() => {
  const list = props.stores.filter(s => {
    if (city.value && s.city !== city.value) return false
    if (category.value && (s.category || 'CITY') !== category.value) return false
    if (onlySelf.value && !(target.value === 'pickup' ? s.selfPickup : s.selfReturn)) return false
    return true
  })
  return position.value ? [...list].sort((a, b) => (distance(a) ?? Infinity) - (distance(b) ?? Infinity)) : list
})
const visibleId = computed(() => filtered.value.some(s => String(s.id) === selectedId.value) ? selectedId.value : '')
function chooseStore(event: Event) {
  const store = filtered.value.find(s => String(s.id) === (event.target as HTMLSelectElement).value)
  if (store) {
    city.value = store.city
    pickOnMap(store)
  }
}
const located = computed(() => filtered.value.filter(hasCoords))
const points = computed(() => {
  const list = located.value
  if (!list.length) return []
  const lats = list.map(s => s.latitude as number), lngs = list.map(s => s.longitude as number)
  const minLat = Math.min(...lats), maxLat = Math.max(...lats)
  const minLng = Math.min(...lngs), maxLng = Math.max(...lngs)
  const latRange = maxLat - minLat || 1, lngRange = maxLng - minLng || 1
  return list.map(s => ({
    store: s,
    x: 8 + 84 * ((s.longitude as number) - minLng) / lngRange,
    y: 88 - 76 * ((s.latitude as number) - minLat) / latRange,
  }))
})
function setPickup(id: number) { emit('update:pickup', String(id)) }
function setReturn(id: number) { emit('update:destination', String(id)) }
function pickOnMap(s: Store) { if (target.value === 'pickup') setPickup(s.id); else setReturn(s.id) }
const isPickup = (s: Store) => String(s.id) === props.pickup
const isReturn = (s: Store) => String(s.id) === props.destination
</script>

<template>
  <section class="store-map box">
    <div class="split">
      <div>
        <h3>地图与附近门店</h3>
        <p class="sub">地图和列表共用同一组虚构网点与筛选条件。仅在点击定位并授权后于本机计算距离，不上传、不保存坐标。</p>
      </div>
      <button type="button" class="soft" @click="showMap = !showMap">{{ showMap ? '收起地图' : '展开地图' }}</button>
    </div>
    <div class="tools">
      <div class="seg" role="group" aria-label="地图选店">
        <button type="button" :aria-pressed="target === 'pickup'" @click="target = 'pickup'">选取车门店</button>
        <button type="button" :aria-pressed="target === 'return'" @click="target = 'return'">选还车门店</button>
      </div>
      <select v-model="city" aria-label="选择城市">
        <option value="">选择城市（全部）</option>
        <option v-for="name in cities" :key="name" :value="name">{{ name }}</option>
      </select>
      <select :value="visibleId" aria-label="选择门店" :disabled="!filtered.length" @change="chooseStore">
        <option disabled value="">{{ filtered.length ? '选择门店' : '暂无匹配门店' }}</option>
        <option v-for="s in filtered" :key="s.id" :value="String(s.id)">{{ city ? s.name : s.city + ' · ' + s.name }}</option>
      </select>
      <select v-model="category" aria-label="网点类型">
        <option value="">全部类型</option>
        <option v-for="[code,label] in storeCategories" :key="code" :value="code">{{ label }}</option>
      </select>
      <label class="inline"><input v-model="onlySelf" type="checkbox"> 仅看{{ target === 'pickup' ? '自助取车' : '自助还车' }}门店</label>
      <div class="location-actions">
        <button type="button" class="soft" :disabled="locating" @click="locate">{{ locating ? '定位中…' : '定位算距离' }}</button>
        <button v-if="position" type="button" class="soft" @click="clearLocation">清除定位</button>
      </div>
    </div>
    <p v-if="geoNote" class="note warning" role="status">{{ geoNote }}</p>
    <p v-if="position" class="note">已按距离从近到远排列（仅本机内存中计算）。</p>
    <p v-if="countNote" class="note">{{ countNote }}</p>
    <div v-if="showMap" class="map-area">
      <div v-if="points.length" class="map" role="group" aria-label="门店示意地图">
        <span class="map-note">示意图 · 点击标记{{ target === 'pickup' ? '设为取车店' : '设为还车店' }}</span>
        <button v-for="p in points" :key="p.store.id" type="button" class="pin"
          :class="{ pickup: isPickup(p.store), drop: isReturn(p.store) }" :style="{ left: p.x + '%', top: p.y + '%' }"
          :title="p.store.name" @click="pickOnMap(p.store)">
          <i />{{ p.store.name }}
          <small v-if="counts[p.store.id] !== undefined">可租 {{ counts[p.store.id] }}</small>
        </button>
      </div>
      <p v-else class="note">当前筛选下暂无可在地图标注的门店（未配置坐标），请直接使用下方列表选店。</p>
    </div>
    <div class="store-cards">
      <article v-for="s in filtered" :key="s.id" class="store-card" :class="{ chosen: isPickup(s) || isReturn(s) }">
        <div class="split">
          <div><b>{{ s.name }}</b> <span class="tag">{{ storeCategoryLabel(s.category) }}</span>
            <span v-if="isPickup(s)" class="tag on">当前取车店</span>
            <span v-if="isReturn(s)" class="tag on">当前还车店</span>
            <span v-if="counts[s.id] !== undefined" class="tag count">当前可租 {{ counts[s.id] }} 辆</span>
          </div>
          <span v-if="distanceText(s)" class="sub">{{ distanceText(s) }}</span>
        </div>
        <p class="sub">{{ s.city }} · {{ s.address }} · {{ hourText(s.openHour) }}–{{ hourText(s.closeHour) }}</p>
        <p v-if="s.selfPickup || s.selfReturn" class="badges">
          <span v-if="s.selfPickup" class="tag">自助取车</span>
          <span v-if="s.selfReturn" class="tag">自助还车</span>
        </p>
        <p v-else class="sub">人工办理取还车</p>
        <p v-if="s.directions" class="sub">指引：{{ s.directions }}</p>
        <div class="actions">
          <a :href="'tel:' + s.phone" class="soft">电话 {{ s.phone }}</a>
          <a :href="navigationUrl(s)" target="_blank" rel="noopener" class="soft">导航</a>
          <button type="button" class="soft" :class="{ go: isPickup(s) }" @click="setPickup(s.id)">{{ isPickup(s) ? '已选取车' : '设为取车店' }}</button>
          <button type="button" class="soft" :class="{ go: isReturn(s) }" @click="setReturn(s.id)">{{ isReturn(s) ? '已选还车' : '设为还车店' }}</button>
        </div>
      </article>
      <p v-if="!filtered.length" class="note">没有符合条件的门店，请调整城市或筛选条件。</p>
    </div>
  </section>
</template>

<style scoped>
.store-map { margin:14px 0; container-type:inline-size }
.tools { display:grid; grid-template-columns:auto minmax(140px,1fr) minmax(145px,1.45fr) minmax(108px,.85fr) auto auto;
  gap:12px; align-items:center; margin:16px 0 10px; font-size:14px }
.tools select,.seg,.tools .soft { height:38px; min-height:0; padding-block:0 }
.tools .soft { padding-inline:12px; white-space:nowrap }
.seg { display:flex; border:1px solid #dbe3ef; border-radius:8px; overflow:hidden }
.seg button { flex:1; border-radius:0; padding:0 12px; white-space:nowrap }
.seg button[aria-pressed="true"] { background:var(--blue); color:white }
.seg button:focus-visible { outline-offset:-3px }
.inline,.location-actions { display:flex; align-items:center; gap:8px; white-space:nowrap }
.inline { font-size:14px; cursor:pointer }
.inline input { width:16px; height:16px; min-height:0; padding:0; margin:0; accent-color:var(--blue); cursor:pointer }
@container (max-width:1040px) {
  .tools { grid-template-columns:auto minmax(0,1fr) auto; gap:10px }
  .tools select { min-width:112px }
  .location-actions { grid-column:3; justify-content:flex-end }
}
@container (max-width:565px) {
  .tools { grid-template-columns:minmax(0,1fr) auto }
  .seg { grid-column:1/-1 }
  .tools select { min-width:0; padding-inline:5px }
  .location-actions { grid-column:1/-1 }
  .location-actions button { flex:1 }
  .inline { font-size:13px; gap:5px }
}
.map-area { margin: 10px 0 14px; }
.map { position: relative; height: 240px; border: 1px solid #dbe3ef; border-radius: 12px;
  background: radial-gradient(circle at 30% 30%, #eaf3ff, #f8fbff 60%, #eef5ff); overflow: hidden; }
.map-note { position: absolute; right: 10px; bottom: 8px; font-size: 12px; color: #6b7a90; }
.pin { position: absolute; transform: translate(-50%, -100%); border: 0; background: transparent; font-size: 12px;
  color: #17406d; cursor: pointer; display: flex; flex-direction: column; align-items: center; max-width: 130px; }
.pin i { width: 14px; height: 14px; border-radius: 50%; background: #1f6feb; border: 2px solid #fff;
  box-shadow: 0 0 0 1px #1f6feb; display: block; margin-bottom: 2px; }
.pin.pickup i { background: #16a34a; box-shadow: 0 0 0 1px #16a34a; }
.pin.drop i { background: #f97316; box-shadow: 0 0 0 1px #f97316; }
.store-cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: 10px; }
.store-card { border: 1px solid #dbe3ef; border-radius: 10px; padding: 10px 12px; background: #fff; }
.store-card.chosen { border-color: #1f6feb; background: #f7fbff; }
.store-card p { margin: 4px 0; }
.badges { display: flex; gap: 6px; }
.tag { display: inline-block; font-size: 12px; padding: 1px 6px; border-radius: 6px; background: #eef3fa; color: #34506f; }
.tag.on { background: #1f6feb; color: #fff; }
.tag.count { background: #ecfdf3; color: #166534; }
.pin small { font-size: 11px; color: #166534; }
.actions { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.actions .soft { font-size: 12px; padding: 4px 8px; text-decoration: none; }
</style>
