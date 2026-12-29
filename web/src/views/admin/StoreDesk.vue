<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { request } from '../../api/client'
import { orderError } from '../../api/order'
import { useStores, hourText, type Store } from '../../api/stores'
import { adminFleet, type AdminVehicle } from '../../api/vehicle'
import { useSession } from '../../stores/session'
import NetworkPanel from '../../components/NetworkPanel.vue'
import SelfReviewPanel from '../../components/SelfReviewPanel.vue'

interface Visit {
  id: number, orderId: number, orderNo: string, storeId: number, day: string, hour: number,
  abnormal: boolean, note: string, fee: number, status: string
}
interface Move { id: number, fromId: number, toId: number, orderId?: number, plateNo: string, status: string }
const { stores, name, storeError, reload } = useStores()
const branch = useSession().user?.storeId
const tabs = ['还车预约', '车辆调度', '自助复核', '门店经营', ...branch ? [] : ['门店与容量', '异地收费']]
const tab = ref(tabs[0])
const visits = ref<Visit[]>([])
const moves = ref<Move[]>([])
const cars = ref<AdminVehicle[]>([])
const vehicleId = ref('')
const toStoreId = ref<number>()
const error = ref('')
const notice = ref('')
const busy = ref(false)
const edit = ref<Partial<Store>>()
const capacities = ref<Record<number,number>>({})
const fees = ref({ localFee: 0, remoteFee: 0 })
const hours = computed(() => Array.from({ length: 24 }, (_, i) => i)
  .filter(h => edit.value && h >= Number(edit.value.openHour) && h < Number(edit.value.closeHour)))
function configure(s?: Store) {
  edit.value = s ? { ...s } : { city:'', name:'', address:'', phone:'', openHour:9, closeHour:18 }
  capacities.value = Object.fromEntries(Array.from({ length:24 }, (_, h) => [h, s?.capacities[h-s.openHour] ?? 3]))
}
async function load() {
  error.value = ''
  try {
    visits.value = await request<Visit[]>('/admin/returns')
    moves.value = await request<Move[]>('/admin/transfers')
    if (!branch) fees.value = await request('/admin/store-fees')
    if (tab.value === '车辆调度') {
      const data: AdminVehicle[] = []
      for (let page = 1; ; page++) {
        const batch = await adminFleet('', page)
        data.push(...batch.items)
        if (data.length >= batch.total || !batch.items.length) break
      }
      cars.value = data
    }
  } catch (e) { error.value = orderError(e) }
}
onMounted(load)
async function save(path: string, data: object) {
  if (busy.value) return
  error.value = notice.value = ''
  busy.value = true
  try {
    await request('/admin/' + path, { method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify(data) })
    edit.value = undefined
    notice.value = '操作已保存'
    await Promise.all([reload(), load()])
  } catch (e) { error.value = orderError(e) }
  finally { busy.value = false }
}
function decide(v: Visit, approve: boolean) {
  const reason = approve ? '' : prompt('请输入拒绝原因（将通知用户）')?.trim()
  if (!approve && !reason) return
  void save('orders/' + v.orderId + '/return-appointments/' + v.id + '/decision',
    { decision: approve ? 'APPROVE' : 'REJECT', reason })
}
</script>
<template>
  <div class="wrap store-desk">
    <div class="split title"><h2>{{ branch ? name(branch) : '连锁门店' }}</h2>
      <button class="soft" @click="load(); reload()">刷新</button></div>
    <div class="tabs pad"><button v-for="t in tabs" :key="t" :class="{on: tab === t}"
      @click="tab = t; notice = ''; load()">{{ t }}</button></div>
    <p v-if="error || storeError" class="error" role="alert">{{ error || storeError }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <section v-if="tab === '还车预约'" class="box">
      <h3>到店安排 · {{ visits.filter(v => v.status === 'PENDING').length }} 笔待审核</h3>
      <p v-if="!visits.length" class="empty">暂无待处理的还车预约</p>
      <article v-for="v in visits" :key="v.id" class="split">
        <div><b>{{ v.day }}　{{ hourText(v.hour) }} – {{ hourText(v.hour+1) }}　{{ name(v.storeId) }}</b>
          <p>{{ v.orderNo }}　异地费 ¥{{ v.fee }}</p>
          <span :class="{error:v.abnormal}">{{ v.abnormal ? '车辆异常' : '车辆正常' }}　{{ v.note }}</span></div>
        <div v-if="v.status === 'PENDING'" class="row">
          <button class="soft" :disabled="busy" @click="decide(v,false)">拒绝</button>
          <button class="go" :disabled="busy" @click="decide(v,true)">通过预约</button>
        </div>
        <RouterLink v-else :to="'/admin/orders?id='+v.orderId">已通过 · 前往验车 →</RouterLink>
      </article>
    </section>
    <section v-if="tab === '车辆调度'" class="box">
      <form class="row" @submit.prevent="save('transfers',{vehicleId,toStoreId})">
        <label>调出车辆<select v-model="vehicleId" required><option value="">选择车辆</option>
          <option v-for="c in cars" :key="c.id" :value="c.id">{{ c.plateNo }} · {{ name(c.currentStoreId) }}</option>
        </select></label>
        <label>调入门店<select v-model="toStoreId" required>
          <option v-for="s in stores" :key="s.id" :value="s.id">{{ s.name }}</option></select></label>
        <button class="go" :disabled="busy">申请调度</button>
      </form>
      <article v-for="move in moves" :key="move.id" class="split">
        <span>{{ move.plateNo }}　{{ name(move.fromId) }} → {{ name(move.toId) }}　{{ move.orderId ? '异地还车' : '人工调度' }}</span>
        <div v-if="!branch && move.status === 'PENDING'" class="row">
          <button class="soft" :disabled="busy" @click="save('transfers/'+move.id+'/decision',{approve:false})">拒绝</button>
          <button class="go" :disabled="busy" @click="save('transfers/'+move.id+'/decision',{approve:true})">批准并确认到店</button>
        </div>
        <b v-else>{{ move.status === 'COMPLETED' ? '已入库' : move.status === 'REJECTED' ? '已拒绝' : '待总部确认' }}</b>
      </article>
    </section>
    <SelfReviewPanel v-if="tab === '自助复核'" />
    <NetworkPanel v-if="tab === '门店经营'" />
    <section v-if="tab === '门店与容量' && !branch" class="box">
      <form v-if="edit" @submit.prevent="save('stores',{...edit, capacities:hours.map(h=>capacities[h])})">
        <div class="grid">
          <label>城市<input v-model="edit.city" required :disabled="!!edit.id" maxlength="40"></label>
          <label>门店名称<input v-model="edit.name" required maxlength="80"></label>
          <label>联系电话<input v-model="edit.phone" required maxlength="24"></label>
          <label>地址<input v-model="edit.address" required maxlength="160"></label>
          <label>开始营业（整点）<input v-model.number="edit.openHour" type="number" min="0" max="23" required></label>
          <label>结束营业（整点）<input v-model.number="edit.closeHour" type="number" min="1" max="24" required></label>
        </div>
        <h3>每小时接待名额 · 设为 0 暂停预约</h3>
        <div class="grid"><label v-for="h in hours" :key="h">{{ hourText(h) }} – {{ hourText(h+1) }}
          <input v-model.number="capacities[h]" type="number" min="0" max="100" required></label></div>
        <div class="row"><button type="button" class="soft" @click="edit = undefined">取消</button>
          <button class="go" :disabled="!hours.length || busy">保存门店</button></div>
      </form>
      <template v-else>
        <button class="go" @click="configure()">新增门店</button>
        <article v-for="s in stores" :key="s.id" class="split">
          <div><b>{{ s.city }} · {{ s.name }}</b>　{{ hourText(s.openHour) }} – {{ hourText(s.closeHour) }}
            <p>{{ s.address }}　{{ s.phone }}</p></div>
          <button class="soft" @click="configure(s)">编辑门店与时段</button>
        </article>
      </template>
    </section>
    <form v-if="tab === '异地收费' && !branch" class="box" @submit.prevent="save('store-fees',fees)">
      <p>同店免费。服务费在折扣后计入，修改不会重算已确认的费用。</p>
      <div class="row">
        <label>同城异店（元）<input v-model.number="fees.localFee" type="number" min="0" step="0.01" required></label>
        <label>跨城归还（元）<input v-model.number="fees.remoteFee" type="number" min="0" step="0.01" required></label>
        <button class="go" :disabled="busy">发布收费规则</button>
      </div>
    </form>
  </div>
</template>
<style scoped>
.store-desk article { border-top:1px solid var(--line); padding:18px 0; margin-top:12px; gap:16px; overflow-wrap:anywhere; }
.store-desk .row { display:flex; gap:12px; align-items:end; flex-wrap:wrap; margin:16px 0; }
.store-desk .grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(200px,1fr)); gap:16px; margin:20px 0; }
.store-desk p { margin:10px 0; }
</style>
