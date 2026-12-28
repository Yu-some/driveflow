<script setup lang="ts">
import { ref, onMounted, computed } from 'vue'
import { request } from '../api/client'
import { useStores, hourText } from '../api/stores'
import { orderError } from '../api/order'

interface Branch {
  id: number, city: string, name: string, fleet: number, renting: number, free: number,
  pickups: number, due: number, returned: number, crossReturns: number, revenue: number
}
interface Network {
  branches: Branch[]
  slots: { storeId: number, hour: number, amount: number }[]
  flows: { fromId: number, toId: number, amount: number }[]
}
const { name, stores } = useStores()
const network = ref<Network>()
const error = ref('')
async function load() {
  error.value = ''
  try { network.value = await request<Network>('/admin/network') }
  catch (e) { error.value = orderError(e) }
}
onMounted(load)
const groups = computed(() => [...new Set(stores.value.map(s => s.city))].sort())
const positions = computed(() => new Map(stores.value.map(s => {
  const same = stores.value.filter(v => v.city === s.city)
  const i = groups.value.indexOf(s.city)
  return [s.id, { x: 90 + (same.findIndex(v => v.id === s.id) + 0.5) * 860 / same.length, y: 52 + i * 118 }]
})))
function route(from: number, to: number) {
  const a = positions.value.get(from)
  const b = positions.value.get(to)
  if (!a || !b) return ''
  const dx = b.x-a.x
  const dy = b.y-a.y
  return 'M ' + a.x + ' ' + a.y + ' q ' + (dx/2-dy*0.3) + ' ' + (dy/2+(dy === 0 ? -72 : dx*0.1)) + ' ' + dx + ' ' + dy
}
const ratio = (a: number, b: number) => b ? (100*a/b).toFixed(1)+'%' : '—'
</script>
<template>
  <section class="box network">
    <div class="split"><h3>门店经营与车辆流向</h3><button class="soft" @click="load">更新数据</button></div>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="network">
      <p class="sub">按累计实收排名 · 实时出租率按当前在租车辆占上架车辆的比例计算，异地占比按实际归还笔数计算。</p>
      <div class="scroll"><table>
        <thead><tr><th>门店</th><th>累计实收</th><th>实时出租率</th><th>可租</th><th>今日待取</th><th>今日应还</th><th>异地占比</th></tr></thead>
        <tbody><tr v-for="s in network.branches" :key="s.id"><td>{{ s.name }}</td><td>¥{{ Number(s.revenue).toFixed(2) }}</td>
          <td>{{ ratio(s.renting,s.fleet) }}</td><td>{{ s.free }}</td><td>{{ s.pickups }}</td><td>{{ s.due }}</td>
          <td>{{ ratio(s.crossReturns,s.returned) }}</td></tr></tbody>
      </table></div>
      <h3>今日预约时段</h3>
      <p v-if="!network.slots.length" class="sub">今日暂无还车预约</p>
      <span v-for="s in network.slots" :key="s.storeId+'-'+s.hour" class="pill">
        {{ name(s.storeId) }} · {{ hourText(s.hour) }}　{{ s.amount }} 辆</span>
      <h3>城市网点与累计流向示意</h3>
      <svg v-if="groups.length" :viewBox="'0 0 980 '+groups.length*118" role="img" aria-label="按城市分组的门店流向示意图">
        <defs><marker id="arrowhead" markerWidth="10" markerHeight="7" refX="8" refY="3.5" orient="auto">
          <path d="M0 0 L10 3.5 L0 7 Z" fill="#246bdb" /></marker></defs>
        <text v-for="(g,i) in groups" :key="g" x="20" :y="58+i*118">{{ g }}</text>
        <path v-for="f in network.flows" :key="f.fromId+'-'+f.toId" :d="route(f.fromId,f.toId)"
          fill="none" stroke="#246bdb" stroke-width="2" marker-end="url(#arrowhead)" />
        <g v-for="[id,p] in positions" :key="id" :transform="'translate('+p.x+','+p.y+')'">
          <circle r="6" fill="#1559c6" stroke="white" stroke-width="2" />
          <text y="26" text-anchor="middle" stroke="#f3f8ff" stroke-width="5" paint-order="stroke">{{ name(id) }}</text>
        </g>
      </svg>
      <span v-for="f in network.flows" :key="f.fromId+'-'+f.toId" class="pill">{{ name(f.fromId) }} → {{ name(f.toId) }} · {{ f.amount }} 次</span>
      <p v-if="!network.flows.length" class="sub">暂无跨店流转记录</p>
    </template>
  </section>
</template>
<style scoped>
.network { margin:20px 0; }
.network h3 { margin:18px 0; }
.network svg { width:100%; background:#f3f8ff; border-radius:12px; fill:#173267; }
.pill { display:inline-block; background:#eaf3ff; color:#1659ba; margin:6px 10px 4px 0; padding:8px 14px; border-radius:18px; }
</style>
