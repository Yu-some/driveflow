<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { request } from '../api/client'
import { orderError, type Order } from '../api/order'
import { loadAuthorizedPreview } from '../api/file'
import { useStores } from '../api/stores'
import { useSession } from '../stores/session'

interface SelfSub { id: number, orderId: number, kind: string, status: string, submittedAt: string, mileageKm: number, energyLevel?: string, conditionNote: string, parkingSpot?: string, photoIds: string[], rejectReason?: string, handoverId?: number }
const { stores, name, reload } = useStores()
const session = useSession()
const canConfigure = !!session.user && session.user.role === 'ADMIN' && !session.user.storeId
const pending = ref<SelfSub[]>([])
const previews = ref<Record<string, string>>({})
const reasons = ref<Record<number, string>>({})
const outPhotos = ref<Record<number, string[]>>({})
const error = ref('')
const busy = ref(false)
const notice = ref('')

async function load() {
  error.value = ''
  try {
    const list = await request<SelfSub[]>('/admin/self-returns?status=PENDING_REVIEW')
    pending.value = list
    for (const s of list) {
      // 取车凭证照片用于与归还照片前后对照
      try {
        const order = await request<Order>('/admin/orders/' + s.orderId)
        const out = order.receipts?.find(r => r.kind === 'OUT')
        outPhotos.value[s.orderId] = out?.photoIds ?? []
        for (const id of [...(out?.photoIds ?? []), ...s.photoIds]) {
          if (!previews.value[id]) previews.value[id] = await loadAuthorizedPreview(id).catch(() => '')
        }
      } catch { /* 凭证不可读时不展示预览 */ }
    }
  } catch (e) { error.value = orderError(e) }
}
async function decide(s: SelfSub, decision: 'APPROVE' | 'REJECT', maintenance = false) {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await request(`/admin/orders/${s.orderId}/self-returns/${s.id}/decision`, {
      method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ decision, reason: reasons.value[s.id] || '', maintenance }),
    })
    notice.value = `申请 #${s.id} 已${decision === 'APPROVE' ? '通过' : '退回'}`
    await load()
  } catch (e) { error.value = orderError(e) } finally { busy.value = false }
}
async function toggle(storeId: number, field: 'selfCheckout' | 'selfReturn', value: boolean) {
  try {
    await request(`/admin/stores/${storeId}/self-service`, { method: 'PATCH', body: JSON.stringify({ [field]: value }) })
    await reload()
  } catch (e) { error.value = orderError(e) }
}
onMounted(load)
</script>

<template>
  <section class="box">
    <h3>自助还车复核 · 前后照片对照</h3>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="sub">{{ notice }}</p>
    <p v-if="!pending.length" class="sub">暂无待复核的自助还车申请。</p>
    <article v-for="s in pending" :key="s.id" class="review">
      <div class="split">
        <b>订单 #{{ s.orderId }} · 申请 #{{ s.id }}</b>
        <span class="sub">提交时刻 {{ s.submittedAt.slice(0, 16).replace('T', ' ') }}（计费截止）</span>
      </div>
      <p>里程 {{ s.mileageKm }} km　油电 {{ s.energyLevel || '—' }}　车位 {{ s.parkingSpot || '—' }}　{{ s.conditionNote }}</p>
      <div class="compare">
        <div>
          <small>出车凭证照片</small>
          <div class="thumbs"><span v-for="id in outPhotos[s.orderId] || []" :key="'o' + id" class="thumb">
            <img v-if="previews[id]" :src="previews[id]" alt="出车照片"></span>
            <span v-if="!(outPhotos[s.orderId] || []).length" class="sub">无</span></div>
        </div>
        <div>
          <small>用户归还提交照片</small>
          <div class="thumbs"><span v-for="id in s.photoIds" :key="'i' + id" class="thumb">
            <img v-if="previews[id]" :src="previews[id]" alt="归还照片"></span></div>
        </div>
      </div>
      <label>复核意见 / 退回原因（退回必填，补件可重新提交）
        <input v-model="reasons[s.id]" maxlength="300" :disabled="busy" placeholder="如：照片不清晰，请补拍右前门">
      </label>
      <div class="acts">
        <button type="button" class="danger" :disabled="busy || !(reasons[s.id] || '').trim()" @click="decide(s, 'REJECT')">退回补件</button>
        <button type="button" class="soft" :disabled="busy" @click="decide(s, 'APPROVE', true)">通过并转维保</button>
        <button type="button" class="go" :disabled="busy" @click="decide(s, 'APPROVE', false)">通过并计费</button>
      </div>
    </article>

    <template v-if="canConfigure">
      <h3 style="margin-top:20px">门店自助能力</h3>
      <table>
        <thead><tr><th>门店</th><th>自助取车</th><th>自助还车</th></tr></thead>
        <tbody>
          <tr v-for="s in stores" :key="s.id">
            <td>{{ name(s.id) }}</td>
            <td><input type="checkbox" :checked="s.selfPickup" @change="toggle(s.id, 'selfCheckout', ($event.target as HTMLInputElement).checked)"></td>
            <td><input type="checkbox" :checked="s.selfReturn" @change="toggle(s.id, 'selfReturn', ($event.target as HTMLInputElement).checked)"></td>
          </tr>
        </tbody>
      </table>
      <p class="sub">自助能力默认关闭；仅总部可配置，开启后用户的订单详情会出现自助入口。</p>
    </template>
  </section>
</template>

<style scoped>
.review { border: 1px solid var(--line); border-radius: 8px; padding: 10px 12px; margin: 10px 0; display: grid; gap: 8px; }
.compare { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 10px; }
.thumbs { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 4px; }
.thumb img { width: 84px; height: 84px; object-fit: cover; border-radius: 6px; }
.acts { display: flex; gap: 8px; flex-wrap: wrap; }
.sub { color: var(--muted); font-size: 13px; }
</style>
