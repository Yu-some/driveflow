<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { createServiceRequest, getTrip, tripError, type Trip } from '../../api/trip'
import { navigationUrl, useStores } from '../../api/stores'
import { loadAuthorizedPreview, uploadError, uploadUserImage } from '../../api/file'
import { inboxChanged } from '../../api/message'

const route = useRoute()
const router = useRouter()
const { stores, storeError } = useStores()
const trip = ref<Trip>()
const error = ref('')
const notice = ref('')
const busy = ref(false)
const currentTime = ref(performance.now())
let loadedAt = currentTime.value
let revision = 0
const form = reactive({ type: 'FAULT', locationNote: '', description: '' })
const orderId = computed(() => String(route.params.id ?? ''))
const secondsUntilReturn = computed(() => {
  if (!trip.value) return 0
  const elapsed = Math.max(0, currentTime.value - loadedAt)
  return (Date.parse(trip.value.returnAt) - Date.parse(trip.value.serverTime) - elapsed) / 1000
})
const remaining = computed(() => Math.max(0, Math.ceil(secondsUntilReturn.value)))
const overdue = computed(() => Math.max(0, Math.floor(-secondsUntilReturn.value)))
const renting = computed(() => trip.value?.order.status === 'RENTING')
const openRequests = computed(() => trip.value?.serviceRequests.filter(item => item.status !== 'CLOSED').length ?? 0)
const returnStore = computed(() => stores.value.find(item => item.id === trip.value?.returnStore.id))
const directionUrl = computed(() => returnStore.value ? navigationUrl(returnStore.value) : '')
const photoIds = ref<string[]>([])
const photoPreviews = ref<Record<string, string>>({})
const photoBusy = ref(false)
const photoError = ref('')
const clockText = (seconds: number) => {
  const hours = Math.floor(seconds / 3600), minutes = Math.floor(seconds % 3600 / 60), sec = seconds % 60
  return `${hours} 小时 ${minutes} 分 ${sec} 秒`
}
const labels: Record<string, string> = { FAULT: '故障', ACCIDENT: '事故', RESCUE: '模拟救援（不会真实派单）', SUPPORT: '客服', SUBMITTED: '已提交', ACCEPTED: '已受理', CLOSED: '已办结' }
async function load() {
  const request = ++revision
  error.value = ''
  try {
    const data = await getTrip(orderId.value)
    if (revision !== request) return
    loadedAt = currentTime.value = performance.now()
    trip.value = data
    for (const item of data.serviceRequests) {
      for (const id of item.photoIds ?? []) {
        if (!photoPreviews.value[id]) photoPreviews.value[id] = await loadAuthorizedPreview(String(id)).catch(() => '')
      }
    }
  }
  catch (e) { if (revision === request) error.value = tripError(e) }
}
async function pickPhotos(event: Event) {
  const files = Array.from((event.target as HTMLInputElement).files ?? [])
  if (!files.length) return
  photoBusy.value = true; photoError.value = ''
  try {
    for (const file of files) {
      const { id } = await uploadUserImage(file, 'SERVICE_REQUEST')
      photoIds.value.push(id)
      photoPreviews.value[id] = await loadAuthorizedPreview(id).catch(() => '')
    }
  } catch (e) { photoError.value = uploadError(e) }
  finally { photoBusy.value = false; (event.target as HTMLInputElement).value = '' }
}
async function submit() {
  busy.value = true; error.value = notice.value = ''
  try {
    await createServiceRequest(orderId.value, { ...form, photoIds: photoIds.value })
    notice.value = '服务请求已提交，可在下方查看受理与办结进度。'
    form.locationNote = form.description = ''
    photoIds.value = []
    await load()
  } catch (e) { error.value = tripError(e) }
  finally { busy.value = false }
}
watch(orderId, () => { trip.value = undefined; void load() }, { immediate: true })
let timer: number | undefined
let refreshTimer: number | undefined
onMounted(() => {
  timer = window.setInterval(() => { currentTime.value = performance.now() }, 1000)
  refreshTimer = window.setInterval(load, 30000)
  window.addEventListener(inboxChanged, load)
  window.addEventListener('focus', load)
})
onBeforeUnmount(() => {
  revision++
  window.clearInterval(timer)
  window.clearInterval(refreshTimer)
  window.removeEventListener(inboxChanged, load)
  window.removeEventListener('focus', load)
})
</script>

<template>
  <section class="wrap trip">
    <div class="split title"><h2>{{ renting ? '我的行程' : '行程服务工单' }}</h2><button class="soft" @click="load">刷新</button></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <template v-if="trip">
      <div class="grid">
        <div class="box"><small>订单</small><h3>{{ trip.order.orderNo }}</h3><span class="pill">{{ trip.order.status }}</span></div>
        <div v-if="renting" class="box"><small>{{ remaining > 0 ? '距离约定归还' : '已超时' }}</small>
          <h3>{{ remaining > 0 ? clockText(remaining) : clockText(overdue) }}</h3>
          <p class="sub">{{ trip.timeModel === 'AGREED_TIME' ? '时刻订单按约定归还时刻截止' : '自然日订单按归还日次日北京零点截止' }}：{{ new Date(trip.returnAt).toLocaleString('zh-CN') }}</p></div>
        <div v-else class="box"><small>还车后服务</small><h3>未结工单 {{ openRequests }} 个</h3>
          <p class="sub">订单已还车或结算，可在此回查既有工单的受理与办结进度。</p></div>
        <div class="box"><small>预计费用</small><h3>¥{{ trip.estimatedAmount }}</h3>
          <p class="sub">实际以还车验收和门店结算为准。</p></div>
      </div>
      <div class="box contact">
        <h3>约定还车门店 · {{ trip.returnStore.name }}</h3>
        <p v-if="returnStore?.address">门店地址：{{ returnStore.address }}</p>
        <p>联系电话：{{ trip.returnStore.phone }}　<a :href="'tel:' + trip.returnStore.phone">拨打门店电话</a></p>
        <p v-if="returnStore?.directions" class="note">取还指引：{{ returnStore.directions }}</p>
        <p v-if="storeError" class="error" role="alert">{{ storeError }}</p>
        <p class="note">倒计时来自服务端时间；本页只读行程，不会修改订单状态。</p>
      </div>
      <div v-if="renting" class="box quick-links">
        <h3>续租、改约与导航</h3>
        <p class="sub">续租、改单与还车预约请前往订单详情办理，提交后由门店审核；导航按门店虚构坐标打开第三方地图。</p>
        <div class="row">
          <button class="go" @click="router.push({ path: '/portal/orders', query: { id: orderId } })">前往订单详情办理续租 / 改约</button>
          <a v-if="directionUrl" class="nav-link" :href="directionUrl" target="_blank" rel="noopener">地图导航</a>
        </div>
      </div>
      <form v-if="renting" class="box request-form" @submit.prevent="submit">
        <h3>故障 / 事故报备与模拟救援</h3>
        <p class="note">本系统只模拟受理流程，不会联系真实救援、保险或交警。</p>
        <label>请求类型<select v-model="form.type"><option value="FAULT">故障</option><option value="ACCIDENT">事故</option><option value="RESCUE">模拟救援（不会真实派单）</option><option value="SUPPORT">客服</option></select></label>
        <label>位置或路段说明<input v-model="form.locationNote" maxlength="300" required placeholder="仅填虚构测试地点"></label>
        <label>情况描述<textarea v-model="form.description" maxlength="500" required rows="3"></textarea></label>
        <label>现场照片（PNG/JPEG，≤5MiB，选填）
          <input type="file" accept="image/jpeg,image/png" multiple :disabled="busy || photoBusy" @change="pickPhotos">
        </label>
        <p v-if="photoIds.length" class="photo-strip">
          <span v-for="id in photoIds" :key="id" class="shot"><img v-if="photoPreviews[id]" :src="photoPreviews[id]" alt="工单照片预览"></span>
        </p>
        <p class="sub">已上传 {{ photoIds.length }} 张照片</p>
        <p v-if="photoError" class="error" role="alert">{{ photoError }}</p>
        <button class="go" :disabled="busy || photoBusy">{{ busy ? '正在提交…' : '提交服务请求' }}</button>
        <p v-if="notice" class="success" role="status">{{ notice }}</p>
      </form>
      <p v-else class="box note">订单已还车或结算，不能再提交新工单；可查看下方既有工单的受理与办结进度。</p>
      <div class="box">
        <h3>服务进度</h3>
        <p v-if="!trip.serviceRequests.length" class="note">暂无服务请求。</p>
        <article v-for="item in trip.serviceRequests" :key="item.id" class="progress-item">
          <div class="split"><b>#{{ item.id }}　{{ labels[item.type] ?? item.type }}</b><span class="pill">{{ labels[item.status] ?? item.status }}</span></div>
          <p>{{ item.locationNote }}　{{ item.description }}</p>
          <div v-if="item.photoIds?.length" class="photo-strip">
            <span v-for="id in item.photoIds" :key="id" class="shot"><img v-if="photoPreviews[id]" :src="photoPreviews[id]" alt="工单照片"></span>
          </div>
          <ol><li v-for="step in item.progress" :key="step.id">{{ new Date(step.createdAt).toLocaleString('zh-CN') }} · {{ labels[step.action] ?? ({ SUBMIT: '提交', ACCEPT: '受理', CLOSE: '办结' } as Record<string,string>)[step.action] ?? step.action }}<span v-if="step.feedback">：{{ step.feedback }}</span></li></ol>
        </article>
      </div>
    </template>
  </section>
</template>

<style scoped>
.trip .box { margin-top:16px; } .trip .grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(220px,1fr)); gap:16px; margin-top:16px; }
.trip .pill { display:inline-block; border-radius:14px; padding:3px 10px; background:#eaf3ff; color:#1659ba; font-size:13px; }
.trip .contact { margin-top:16px; } .request-form { display:grid; gap:10px; } .request-form label { display:grid; gap:6px; font-weight:600; }
.request-form input,.request-form select,.request-form textarea { padding:9px; border:1px solid var(--line); border-radius:8px; }
.progress-item { border-top:1px solid var(--line); padding-top:12px; margin-top:12px; } .error { color:#c0392b; } .success { color:#087443; }
.quick-links .row { margin-top:8px; }
.nav-link { display:inline-flex; align-items:center; border-radius:8px; padding:10px 16px; background:var(--soft); color:#075ed5; font-weight:700; text-decoration:none; }
.photo-strip { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin:4px 0; }
.shot img { width:64px; height:64px; object-fit:cover; border-radius:6px; }
</style>
