<script setup lang="ts">
import NetworkPanel from '../../components/NetworkPanel.vue'
import { onBeforeUnmount, onMounted, nextTick, ref } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { statistics, storeBoard, type Stats, type StoreBoard, type Bookings } from '../../api/statistics'
import { orderError } from '../../api/order'
import { useSession } from '../../stores/session'

echarts.use([BarChart, GridComponent, TooltipComponent, CanvasRenderer])

const startDate = ref('')
const endDate = ref('')
const other = (b: Bookings) => b.total - b.pending - b.approved - b.rejected - b.cancelled
const receipts = ref(false)
const branch = useSession().user?.storeId
const stats = ref<Stats>()
const board = ref<StoreBoard>()
const error = ref('')
const loading = ref(false)
const revenueEl = ref<HTMLDivElement>()
const rankEl = ref<HTMLDivElement>()
let revenueChart: echarts.ECharts | null = null
let rankChart: echarts.ECharts | null = null

function today(offset = 0) {
  return new Date(Date.now() + (8 + 24 * offset) * 3600000).toISOString().slice(0, 10)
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
  if (revenueEl.value && stats.value.revenueByDay.length) {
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
  if (rankEl.value && stats.value.popularModels.length) {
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
  startDate.value = today(-29)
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
      <div v-if="board?.bookings" class="booking-summary">
        <div class="box"><small>区间下单</small><h3>{{ board.bookings.total }} 单</h3></div>
        <div class="box"><small>待审批</small><h3>{{ board.bookings.pending }} 单</h3></div>
        <div class="box"><small>已通过待取车</small><h3>{{ board.bookings.approved }} 单</h3></div>
        <div class="box"><small>已取消或驳回</small><h3>{{ board.bookings.cancelled + board.bookings.rejected }} 单</h3></div>
      </div>
      <template v-if="!branch && stats">
        <div class="grid" style="margin-top:18px">
          <div class="box"><small>区间已收款收入</small><h3>¥{{ revenueTotal() }}</h3></div>
          <div class="box"><small>当前出租中订单</small><h3>{{ stats.rentingCount }}</h3></div>
          <div class="box"><small>区间出租率</small><h3>{{ utilizationText() }}</h3></div>
        </div>
        <div v-show="stats.revenueByDay.length || stats.popularModels.length" class="two" style="margin-top:18px">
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
        <div class="split ledger-head">
          <h3>分店台账</h3>
          <div v-if="board.bookings" class="row">
            <button :class="receipts ? 'soft' : 'go'" :aria-pressed="!receipts" @click="receipts=false">订单分布</button>
            <button :class="receipts ? 'go' : 'soft'" :aria-pressed="receipts" @click="receipts=true">收款与在租</button>
          </div>
        </div>
        <p v-if="!board.branches.length" class="note">所选区间暂无门店台账。</p>
        <div v-else class="scroll">
          <table v-if="board.bookings && !receipts" class="bookings">
            <thead><tr><th>取车门店</th><th>城市</th><th>下单总数</th><th>待审批</th><th>已通过</th><th>已驳回</th><th>已取消</th><th>其他状态</th></tr></thead>
            <tbody>
              <tr v-for="b in board.branches" :key="b.storeId">
                <td>{{ b.storeName }}</td><td>{{ b.city }}</td>
                <td><strong>{{ b.bookings.total }}</strong></td>
                <td>{{ b.bookings.pending || '—' }}</td><td>{{ b.bookings.approved || '—' }}</td>
                <td>{{ b.bookings.rejected || '—' }}</td><td>{{ b.bookings.cancelled || '—' }}</td>
                <td>{{ other(b.bookings) || '—' }}</td>
              </tr>
            </tbody>
            <tfoot><tr><th colspan="2">合计</th><th>{{ board.bookings.total }}</th>
              <th>{{ board.bookings.pending }}</th><th>{{ board.bookings.approved }}</th>
              <th>{{ board.bookings.rejected }}</th><th>{{ board.bookings.cancelled }}</th>
              <th>{{ other(board.bookings) }}</th></tr></tfoot>
          </table>
          <table v-else>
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
      <p v-if="board.bookings && !receipts" class="sub ledger-note">按北京时间和取车门店统计区间内创建的订单，状态取当前值。其他状态包括在租、已还车、已结算和已过期等。横线表示该状态为零。</p>
      <p v-else class="sub" style="margin-top:12px;color:#435573">口径：收入与结算单按还车门店归属，在租单按约定还车门店归属；合计行等于各分店相加，可与线下台账逐笔核对。营收只计结算单一次；押金冻结/解冻、租后押金扣款与预收款均不计入营收，账单另列应收、净已付与差额。</p>
      </div>
      <p v-if="board" class="sub" style="margin-top:14px;color:#435573">数据截止：{{ new Date(board.asOf).toLocaleString('zh-CN') }}；收入仅统计已收款订单。</p>
      <p v-else-if="!loading" class="box empty">暂无统计数据。</p>
    </template>
    <NetworkPanel />
  </section>
</template>

<style scoped>
.booking-summary { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:14px; margin-top:18px }
.booking-summary .box,.grid .box { padding:16px 20px }
.booking-summary h3,.grid h3 { margin:6px 0 0; font-variant-numeric:tabular-nums }
.booking-summary .box:first-child { background:#095fda; color:white }
.booking-summary .box:first-child :is(h3,small) { color:white }
.ledger-head { margin-bottom:14px; gap:10px; flex-wrap:wrap }
.ledger-head button { padding:8px 14px }
.ledger-note { margin-top:14px }
.bookings { min-width:720px; font-variant-numeric:tabular-nums }
.bookings :is(td,th):nth-child(n+3),.bookings tfoot th:nth-child(2) { text-align:right }
.bookings strong { color:#095fda }
tfoot { background:#edf5ff }
@media(max-width:800px){ .booking-summary { grid-template-columns:repeat(2,minmax(0,1fr)) } }
</style>
