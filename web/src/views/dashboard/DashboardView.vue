<script setup lang="ts">
import NetworkPanel from '../../components/NetworkPanel.vue'
import { onBeforeUnmount, onMounted, nextTick, ref } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { statistics, storeBoard, type Stats, type StoreBoard } from '../../api/statistics'
import { orderError } from '../../api/order'
import { useSession } from '../../stores/session'

echarts.use([BarChart, GridComponent, TooltipComponent, CanvasRenderer])

const startDate = ref('')
const endDate = ref('')
const branch = useSession().user?.storeId
const stats = ref<Stats>()
const board = ref<StoreBoard>()
const error = ref('')
const loading = ref(false)
const revenueEl = ref<HTMLDivElement>()
const rankEl = ref<HTMLDivElement>()
let revenueChart: echarts.ECharts | null = null
let rankChart: echarts.ECharts | null = null

function today() {
  const d = new Date()
  return d.toISOString().slice(0, 10)
}
function defaultStart() {
  const d = new Date()
  d.setDate(d.getDate() - 6)
  return d.toISOString().slice(0, 10)
}
const revenueTotal = () => stats.value
  ? stats.value.revenueByDay.reduce((sum, d) => sum + Number(d.amount), 0).toFixed(2)
  : '0.00'
const utilizationText = () => stats.value?.utilization == null
  ? '—'
  : (Number(stats.value.utilization) * 100).toFixed(1) + '%'

async function load() {
  if (!startDate.value || !endDate.value) return
  loading.value = true
  error.value = ''
  try {
    if (branch) {
      // 门店管理员只调本店台账接口，不调用总部专用的区间经营统计。
      stats.value = undefined
      board.value = await storeBoard(startDate.value, endDate.value)
    } else {
      stats.value = await statistics(startDate.value, endDate.value)
      board.value = await storeBoard(startDate.value, endDate.value)
    }
    await nextTick()
    renderCharts()
  } catch (e) {
    error.value = orderError(e)
  } finally {
    loading.value = false
  }
}
function renderCharts() {
  if (!stats.value) return
  if (revenueEl.value) {
    revenueChart?.dispose()
    revenueChart = echarts.init(revenueEl.value)
    revenueChart.setOption({
      tooltip: { trigger: 'axis', valueFormatter: (v: unknown) => '¥' + v },
      grid: { left: 56, right: 16, top: 24, bottom: 28 },
      xAxis: { type: 'category', data: stats.value.revenueByDay.map(d => d.date) },
      yAxis: { type: 'value', axisLabel: { formatter: '¥{value}' } },
      series: [{ type: 'bar', data: stats.value.revenueByDay.map(d => Number(d.amount)),
        itemStyle: { color: '#167bff' } }],
    })
  }
  if (rankEl.value) {
    rankChart?.dispose()
    rankChart = echarts.init(rankEl.value)
    rankChart.setOption({
      tooltip: { trigger: 'axis' },
      grid: { left: 110, right: 24, top: 16, bottom: 28 },
      xAxis: { type: 'value' },
      yAxis: { type: 'category', data: stats.value.popularModels.map(r => r.model).reverse() },
      series: [{ type: 'bar', data: stats.value.popularModels.map(r => r.count).reverse(),
        itemStyle: { color: '#0563f6' } }],
    })
  }
}
function resize() {
  revenueChart?.resize()
  rankChart?.resize()
}
onMounted(() => {
  startDate.value = defaultStart()
  endDate.value = today()
  load()
  window.addEventListener('resize', resize)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', resize)
  revenueChart?.dispose()
  rankChart?.dispose()
})
</script>

<template>
  <section class="wrap">
    <div class="split title">
      <h2>{{ branch ? '门店经营台账' : '经营大屏' }}</h2>
      <button class="soft" :disabled="loading" @click="load">刷新</button>
    </div>
    <form class="searchbar" @submit.prevent="load">
      <label>开始日期<input v-model="startDate" type="date" required /></label>
      <label>结束日期<input v-model="endDate" type="date" :min="startDate" required /></label>
      <button class="go searchbtn" :disabled="loading">查询</button>
    </form>
    <p v-if="error" role="alert" class="note" style="margin-top:16px;color:#c0392b">{{ error }}</p>
    <template v-else>
      <template v-if="!branch && stats">
        <div class="grid" style="margin-top:18px">
          <div class="box"><small>区间已收款收入</small><h3>¥{{ revenueTotal() }}</h3></div>
          <div class="box"><small>当前出租中订单</small><h3>{{ stats.rentingCount }}</h3></div>
          <div class="box"><small>区间出租率</small><h3>{{ utilizationText() }}</h3></div>
        </div>
        <div class="two" style="margin-top:18px">
          <div class="box">
            <h3>每日收入</h3>
            <p v-if="!stats.revenueByDay.length" class="note">所选区间暂无已收款订单。</p>
            <div v-show="stats.revenueByDay.length" ref="revenueEl" style="height:280px"></div>
          </div>
          <div class="box">
            <h3>热门车型排行</h3>
            <p v-if="!stats.popularModels.length" class="note">所选区间暂无出车记录。</p>
            <div v-show="stats.popularModels.length" ref="rankEl" style="height:280px"></div>
          </div>
        </div>
      </template>
      <div v-if="board" class="box" style="margin-top:18px">
        <h3>分店台账</h3>
        <p v-if="!board.branches.length" class="note">所选区间暂无门店台账。</p>
        <div v-else class="scroll">
          <table>
            <thead>
              <tr><th>门店</th><th>城市</th><th>区间已收款</th><th>结算单数</th><th>在租单数</th><th>异地还车</th></tr>
            </thead>
            <tbody>
              <tr v-for="b in board.branches" :key="b.storeId">
                <td>{{ b.storeName }}</td>
                <td>{{ b.city }}</td>
                <td>¥{{ b.revenue }}</td>
                <td>{{ b.settledCount }}</td>
                <td>{{ b.rentingCount }}</td>
                <td>{{ b.relocationCount }}</td>
              </tr>
            </tbody>
            <tfoot>
              <tr>
                <th>合计</th><th></th><th>¥{{ board.revenueTotal }}</th>
                <th>{{ board.settledTotal }}</th><th>{{ board.rentingTotal }}</th><th>{{ board.relocationTotal }}</th>
              </tr>
            </tfoot>
          </table>
        </div>
      <p class="sub" style="margin-top:12px;color:#435573">口径：收入与结算单按还车门店归属，在租单按约定还车门店归属；合计行等于各分店相加，可与线下台账逐笔核对。营收只计结算单一次；押金冻结/解冻、租后押金扣款与预收款均不计入营收，账单另列应收、净已付与差额。</p>
      </div>
      <p v-if="board" class="sub" style="margin-top:14px;color:#435573">数据截止：{{ new Date(board.asOf).toLocaleString('zh-CN') }}；收入仅统计已收款订单。</p>
      <p v-else-if="!loading" class="box empty">暂无统计数据。</p>
    </template>
    <NetworkPanel />
  </section>
</template>
