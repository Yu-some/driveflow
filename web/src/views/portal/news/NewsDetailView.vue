<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { categoryLabels, formatDateTime, newsError, publicNewsDetail, type News } from '../../../api/news'
import DriveIcon from '../../../components/DriveIcon.vue'

const route = useRoute()
const router = useRouter()
const article = ref<News>()
const loading = ref(true)
const error = ref('')
let latest = 0

async function load() {
  const token = ++latest
  loading.value = true
  error.value = ''
  article.value = undefined
  try {
    const result = await publicNewsDetail(String(route.params.id ?? ''))
    if (token === latest) article.value = result
  } catch (e) {
    if (token === latest) error.value = newsError(e)
  } finally {
    if (token === latest) loading.value = false
  }
}
watch(() => route.params.id, () => void load(), { immediate: true })
</script>

<template>
  <div class="wrap">
    <div class="crumb-row">
      <button class="soft" @click="router.push('/portal/news')"><DriveIcon name="arrow" />返回新闻资讯</button>
    </div>
    <p v-if="loading" class="box empty">正在加载资讯…</p>
    <section v-else-if="error" class="box empty">
      <p role="alert">{{ error }}</p>
      <div class="row retry">
        <button class="soft" @click="router.push('/portal/news')">查看其他资讯</button>
        <button class="line" @click="load">重新加载</button>
      </div>
    </section>
    <article v-else-if="article" class="box article">
      <div class="row meta">
        <span class="tag">{{ categoryLabels[article.category] }}</span>
        <span class="sub">发布日期　{{ formatDateTime(article.publishAt) }}</span>
        <span v-if="article.expireAt" class="sub">有效期至　{{ formatDateTime(article.expireAt) }}</span>
      </div>
      <h1>{{ article.title }}</h1>
      <p class="body">{{ article.body }}</p>
      <div class="note">公告与活动文案仅作信息展示，不会自动改变车辆日租、计价规则或已确认订单的价格。</div>
      <div class="row actions">
        <button class="go" @click="router.push('/portal/vehicles')">查看可租车辆</button>
        <button v-if="article.category === 'PROMOTION'" class="soft" @click="router.push('/portal/offers')">查看优惠活动</button>
      </div>
    </article>
  </div>
</template>

<style scoped>
.crumb-row { margin:20px 0 14px; }
.crumb-row .icon { width:16px; vertical-align:-3px; margin-right:4px; transform:rotate(180deg); }
.article { max-width:920px; margin:0 auto; padding:clamp(22px,4vw,46px); }
.meta { gap:14px; margin-bottom:16px; }
.article h1 { font-size:clamp(26px,3.2vw,38px); line-height:1.4; margin:0 0 20px; }
.body { white-space:pre-wrap; overflow-wrap:anywhere; font-size:16px; line-height:1.9; color:#24364f; padding-bottom:24px; }
.actions { margin-top:20px; }
.retry { justify-content:center; margin-top:14px; }
@media(max-width:600px) { .article { padding:20px 16px; } .body { font-size:15px; } }
</style>
