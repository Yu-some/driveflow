<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useSession } from '../../stores/session'
import { decideServiceRequest, listServiceRequests, tripError, type ServiceRequest } from '../../api/trip'
import { loadAuthorizedPreview } from '../../api/file'

const branch = useSession().user?.storeId
const status = ref('SUBMITTED')
const items = ref<ServiceRequest[]>([])
const page = ref(1)
const total = ref(0)
const size = 20
let revision = 0
const previews = ref<Record<string, string>>({})
const busy = ref<number>()
const loading = ref(false)
const error = ref('')
const notice = ref('')
const tabs = [['SUBMITTED', '待受理'], ['ACCEPTED', '处理中'], ['CLOSED', '已办结']]
const typeLabel: Record<string,string> = { FAULT: '故障', ACCIDENT: '事故', RESCUE: '模拟救援', SUPPORT: '客服' }
const statusLabel: Record<string,string> = { SUBMITTED: '待受理', ACCEPTED: '处理中', CLOSED: '已办结' }

async function load(target = page.value) {
  const request = ++revision
  loading.value = true; error.value = ''
  try {
    const result = await listServiceRequests(status.value, target, size)
    if (request !== revision) return
    if (target > 1 && !result.items.length) { await load(Math.max(1, Math.ceil(result.total / size))); return }
    items.value = result.items
    page.value = result.page
    total.value = result.total
    for (const item of result.items) {
      for (const id of item.photoIds ?? []) {
        if (!previews.value[id]) previews.value[id] = await loadAuthorizedPreview(String(id)).catch(() => '')
      }
    }
  }
  catch (e) { if (request === revision) error.value = tripError(e) }
  finally { if (request === revision) loading.value = false }
}
async function act(item: ServiceRequest, action: 'ACCEPT' | 'CLOSE') {
  const feedback = prompt(action === 'ACCEPT' ? '请输入受理反馈' : '请输入办结反馈')?.trim()
  if (!feedback) return
  busy.value = item.id; error.value = notice.value = ''
  try {
    await decideServiceRequest(item.id, action, feedback)
    notice.value = `请求 #${item.id} 已${action === 'ACCEPT' ? '受理' : '办结'}`
    await load()
  } catch (e) { error.value = tripError(e) }
  finally { busy.value = undefined }
}
onMounted(load)
</script>

<template>
  <section class="wrap">
    <div class="split title"><h2>用车服务工单</h2><button class="soft" @click="load()">刷新</button></div>
    <p class="note">{{ branch ? '仅显示提交时约定还车店为本店的请求。' : '总部可查看全部受理店请求并代为办理。' }}
      所有救援/事故处理均为模拟，不联系真实救援或保险。</p>
    <div class="tabs pad"><button v-for="[value,label] in tabs" :key="value" :class="{on:status===value}"
      @click="status=value; notice=''; load(1)">{{ label }}</button></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>
    <p v-if="loading" class="box empty">正在加载…</p>
    <p v-else-if="!items.length" class="box empty">当前没有{{ statusLabel[status] }}工单。</p>
    <article v-for="item in items" :key="item.id" class="box ticket">
      <div class="split">
        <div><h3>#{{ item.id }}　{{ typeLabel[item.type] ?? item.type }}　<span class="pill">{{ statusLabel[item.status] ?? item.status }}</span></h3>
          <p>订单 #{{ item.orderId }}　{{ item.locationNote }}</p><p>{{ item.description }}</p></div>
        <div class="row">
          <button v-if="item.status==='SUBMITTED'" class="go" :disabled="busy===item.id" @click="act(item,'ACCEPT')">受理</button>
          <button v-if="item.status==='ACCEPTED'" class="go" :disabled="busy===item.id" @click="act(item,'CLOSE')">办结</button>
        </div>
      </div>
      <div v-if="item.photoIds?.length" class="thumbs">
        <span v-for="id in item.photoIds" :key="id" class="shot"><img v-if="previews[id]" :src="previews[id]" alt="工单照片"></span>
      </div>
      <ol><li v-for="step in item.progress" :key="step.id">{{ new Date(step.createdAt).toLocaleString('zh-CN') }} · {{ step.action }}<span v-if="step.feedback">：{{ step.feedback }}</span></li></ol>
    </article>
    <div v-if="!loading && !error && total > size" class="split pad">
      <button class="soft" :disabled="page === 1" @click="load(page - 1)">上一页</button>
      <span>第 {{ page }} / {{ Math.ceil(total / size) }} 页 · {{ total }} 个工单</span>
      <button class="soft" :disabled="page * size >= total" @click="load(page + 1)">下一页</button>
    </div>
  </section>
</template>

<style scoped>
.ticket { margin-top:14px; } .ticket h3 { margin:0; } .pill { font-size:13px; padding:3px 9px; border-radius:12px; background:#eef3fa; }
.row { display:flex; align-items:center; } .error { color:#c0392b; } .success { color:#087443; }
.thumbs { display:flex; flex-wrap:wrap; gap:6px; margin-top:8px; }
.shot img { width:72px; height:72px; object-fit:cover; border-radius:6px; }
</style>
