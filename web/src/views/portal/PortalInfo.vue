<script setup lang="ts">
import { ref, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request } from '../../api/client'
import { orderError, type Page } from '../../api/order'
import { categoryLabels, formatDateTime, publicNews, type News } from '../../api/news'
import { listMessages, markMessageRead, type Message } from '../../api/message'

interface Offers { weekendRate:number, tiers:{ minDays:number, rate:number }[] }
const titles:Record<string,string> = { news:'新闻资讯', offers:'优惠活动', help:'帮助中心', messages:'站内消息' }
const route = useRoute()
const router = useRouter()
const section = ref('')
const newsList = ref<Page<News>>()
const messages = ref<Page<Message>>()
const offers = ref<Offers>()
const promotions = ref<News[]>([])
const onlyUnread = ref(false)
const error = ref('')
const loading = ref(false)
const page = ref(1)
const faq = [
  ['可以异地还车吗？','支持同店、同城异店和跨城归还。下单时查看服务费，取车后在订单详情预约时段。更换门店须经目标门店审核，未预约可在约定门店现场还车。'],
  ['如何查看审核进度？','从个人中心进入我的订单，打开订单时间轴。通过和拒绝的通知也会出现在右上角的消息中心。'],
  ['如何计费和取消预约？','含取车日，不含归还日。出车前可在订单中填写原因取消。提前归还可在订单详情申请提前还车退款，按实际租期重算租金与保障费，差额在结算时原路退回；逾期按下单时的基础日租逐日补收。'],
]
let latest = 0
async function load(index:number) {
  const version = ++latest
  loading.value = true
  try {
    if (section.value === 'news') {
      const batch = await publicNews(index, 20)
      if (version === latest) { newsList.value = batch; page.value = index }
    }
    if (section.value === 'offers') {
      const [pricing, feed] = await Promise.all([request<Offers>('/offers'), publicNews(1, 100)])
      if (version === latest) {
        offers.value = pricing
        promotions.value = feed.items.filter(item => item.category === 'PROMOTION')
        page.value = 1
      }
    }
    if (section.value === 'messages') {
      const batch = await listMessages(onlyUnread.value, index, 20)
      if (version === latest) { messages.value = batch; page.value = index }
    }
    if (version === latest) error.value = ''
  } catch (e) { if (version === latest) error.value = orderError(e) }
  finally { if (version === latest) loading.value = false }
}
watch(() => [route.params.section, route.path] as const, ([value]) => {
  section.value = value ? String(value) : route.path === '/portal/news' ? 'news' : ''
  onlyUnread.value = false
  newsList.value = undefined
  messages.value = undefined
  offers.value = undefined
  promotions.value = []
  error.value = ''
  page.value = 1
  void load(1)
}, { immediate:true })
const timer = window.setInterval(() => {
  if (section.value === 'messages') void load(page.value)
}, 5000)
onUnmounted(() => clearInterval(timer))
async function view(item: Message) {
  try {
    if (!item.readAt) await markMessageRead(item.id)
    await router.push({path:'/portal/orders',query:{id:item.orderId}})
  } catch (e) { error.value = orderError(e) }
}
function unreadFilter(value: boolean) {
  if (onlyUnread.value === value) return
  onlyUnread.value = value
  void load(1)
}
function openNews(id: string) {
  void router.push('/portal/news/' + id)
}
</script>
<template>
  <div class="wrap">
    <div class="title split"><h2>{{ titles[section] }}</h2>
      <button class="go" @click="router.push('/portal/vehicles')">查看可租车辆</button>
    </div>
    <p v-if="error" role="alert" class="error note warning">{{ error }}</p>
    <section v-else-if="section === 'help'" class="box">
      <details v-for="[q,a] in faq" :key="q"><summary>{{ q }}</summary><p>{{ a }}</p></details>
    </section>
    <template v-else-if="section === 'offers' && offers">
      <div class="grid">
        <article v-for="tier in offers.tiers" :key="tier.minDays" class="box">
          <span class="tag">长租优惠</span><h2>租满 {{ tier.minDays }} 天</h2>
          <div class="price">{{ Number((tier.rate*10).toFixed(3)) }} 折</div>
          <p>按整个租期的逐日合计计算。</p>
        </article>
      </div>
      <p class="note pad">仅取满足条件的最高天数档，不叠加。周末按基础日租的 {{ offers.weekendRate * 100 }}% 计费，确认预约后保留原价。</p>
      <section v-if="promotions.length" class="promo-section">
        <div class="split"><h3>活动公告</h3><small class="sub">公告仅作展示，不自动改变报价</small></div>
        <div class="news-grid">
          <article v-for="story in promotions" :key="story.id" class="box news-card">
            <div class="row"><span class="tag">优惠活动</span><time class="sub" :datetime="story.publishAt">{{ formatDateTime(story.publishAt) }}</time></div>
            <h3>{{ story.title }}</h3>
            <p class="preview">{{ story.body }}</p>
            <button class="soft" @click="openNews(story.id)">查看详情</button>
          </article>
        </div>
      </section>
    </template>
    <section v-else-if="section === 'news' && newsList">
      <p v-if="!newsList.total" class="box empty">暂无已发布资讯，请稍后再来看看。</p>
      <div v-else class="news-grid">
        <article v-for="story in newsList.items" :key="story.id" class="box news-card">
          <div class="row"><span class="tag">{{ categoryLabels[story.category] }}</span><time class="sub" :datetime="story.publishAt">{{ formatDateTime(story.publishAt) }}</time></div>
          <h3>{{ story.title }}</h3>
          <p class="preview">{{ story.body }}</p>
          <button class="soft" @click="openNews(story.id)">查看详情</button>
        </article>
      </div>
    </section>
    <section v-else-if="section === 'messages' && messages">
      <div class="tabs message-tabs">
        <button :class="{ on: !onlyUnread }" :disabled="loading" @click="unreadFilter(false)">全部消息</button>
        <button :class="{ on: onlyUnread }" :disabled="loading" @click="unreadFilter(true)">仅看未读</button>
      </div>
      <div class="box">
        <p v-if="!messages.total" class="empty">{{ onlyUnread ? '没有未读消息。' : '暂无消息，审核结果会显示在这里。' }}</p>
        <article v-for="item in messages.items" :key="item.id" class="split message-item">
          <div><span class="tag" :class="{ unread: !item.readAt }">{{ item.readAt ? '已读' : '未读' }}</span>　{{ item.content }}
            <p class="sub"><time :datetime="item.createdAt">{{ formatDateTime(item.createdAt) }}</time></p></div>
          <button class="soft" @click="view(item)">查看订单</button>
        </article>
      </div>
    </section>
    <p v-else>加载中…</p>
    <div v-if="section === 'news' || section === 'messages'" class="split pagination">
      <span class="sub">第 {{ page }} 页 · 共 {{ (section === 'messages' ? messages : newsList)?.total ?? 0 }} 条</span>
      <div class="row">
        <button class="soft" :disabled="loading || page === 1" @click="load(page-1)">上一页</button>
        <button class="soft" :disabled="loading || page*20 >= ((section === 'messages' ? messages : newsList)?.total || 0)" @click="load(page+1)">下一页</button>
      </div>
    </div>
  </div>
</template>
<style scoped>
.news-grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:18px; }
.news-card { display:flex; flex-direction:column; align-items:flex-start; }
.news-card h3 { font-size:19px; overflow-wrap:anywhere; }
.news-card .preview { white-space:pre-wrap; overflow-wrap:anywhere; display:-webkit-box; -webkit-line-clamp:4; -webkit-box-orient:vertical; overflow:hidden; }
.news-card .soft { margin-top:auto; }
.promo-section { margin-top:6px; }
.promo-section > .split { margin:22px 0 12px; }
.promo-section .news-card > .row { margin-bottom:6px; }
.message-tabs { margin-bottom:14px; }
.message-item { padding:14px 0; border-bottom:1px solid var(--line); align-items:flex-start; overflow-wrap:anywhere; }
.message-item:last-child { border-bottom:0; }
.message-item > div { min-width:0; flex:1; }
.message-item .tag { display:inline-block; }
.message-item .tag.unread { background:#ffebe8; color:#b03626; }
.pagination { margin-top:16px; }
@media(max-width:760px) { .news-grid { grid-template-columns:1fr; } }
</style>
