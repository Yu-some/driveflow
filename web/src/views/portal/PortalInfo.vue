<script setup lang="ts">
import { ref, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request } from '../../api/client'
import { orderError, type Page } from '../../api/order'

interface News { id:string, title:string, body:string }
interface Offers { weekendRate:number, tiers:{ minDays:number, rate:number }[] }
interface Message { id:string, orderId:string, content:string, createdAt:string, readAt?:string }
const titles:Record<string,string> = { news:'新闻资讯', offers:'优惠活动', help:'帮助中心', messages:'站内消息' }
const route = useRoute()
const router = useRouter()
const section = ref('')
const news = ref<Page<News>>()
const messages = ref<Page<Message>>()
const offers = ref<Offers>()
const error = ref('')
const page = ref(1)
const faq = [
  ['可以异地还车吗？','当前只提供天津中心店同店取还。选好租期后，系统会列出可用车辆。'],
  ['如何查看审核进度？','从个人中心进入我的订单，打开订单时间轴。通过和拒绝的通知也会出现在右上角的消息中心。'],
  ['如何计费和取消预约？','含取车日，不含归还日。出车前可在订单中填写原因取消。提前归还按原租金结算，逾期按下单时的基础日租逐日补收。'],
]
let latest = 0
async function load(index:number) {
  const version = ++latest
  const suffix = '?page=' + index
  try {
    if (section.value === 'news') news.value = await request<Page<News>>('/news' + suffix)
    if (section.value === 'offers') offers.value = await request<Offers>('/offers')
    if (section.value === 'messages') {
      const batch = await request<Page<Message>>('/messages' + suffix)
      if (version === latest) messages.value = batch
    }
    if (version === latest) { page.value = index; error.value = '' }
  } catch (e) { if (version === latest) error.value = orderError(e) }
}
watch(() => route.params.section, value => {
  section.value = String(value)
  void load(1)
}, { immediate:true })
const timer = window.setInterval(() => {
  if (section.value === 'messages') void load(page.value)
},5000)
onUnmounted(() => clearInterval(timer))
async function view(item: Message) {
  try {
    if (!item.readAt) await request('/messages/' + item.id, {method:'PATCH', body:JSON.stringify({ read:true })})
    await router.push({path:'/portal/orders',query:{id:item.orderId}})
  } catch (e) { error.value = orderError(e) }
}
</script>
<template>
  <div class="wrap">
    <div class="title split"><h2>{{ titles[section] }}</h2>
      <button class="go" @click="router.push('/portal/vehicles')">查看可租车辆</button>
    </div>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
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
    </template>
    <section v-else-if="section === 'news' && news" class="box">
      <p v-if="!news.total">暂无已发布资讯。</p>
      <article v-for="story in news.items" :key="story.id"><h3>{{ story.title }}</h3><p>{{ story.body }}</p></article>
    </section>
    <section v-else-if="section === 'messages' && messages" class="box">
      <p v-if="!messages.total">暂无消息。</p>
      <article v-for="item in messages.items" :key="item.id" class="split">
        <div><span class="tag">{{ item.readAt ? '已读' : '未读' }}</span>　{{ item.content }}
          <p class="sub">{{ new Date(item.createdAt).toLocaleString('zh-CN') }}</p></div>
        <button class="soft" @click="view(item)">查看订单</button>
      </article>
    </section>
    <p v-else>加载中…</p>
    <div v-if="['messages','news'].includes(section) && ((section === 'messages' ? messages : news)?.total || 0) > 20" class="split pagination">
      <button :disabled="page === 1" @click="load(page-1)">上一页</button>
      第 {{ page }} 页
      <button :disabled="page*20 >= ((section === 'messages' ? messages : news)?.total || 0)" @click="load(page+1)">下一页</button>
    </div>
  </div>
</template>
