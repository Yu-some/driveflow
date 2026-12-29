<script setup lang="ts">
import { ref, watch } from 'vue'
import { listMyReviews, memberError, reviewOrder, type MemberReview } from '../api/member'
import DriveIcon from './DriveIcon.vue'

const props = defineProps<{ orderId: string }>()
const emit = defineEmits<{ reviewed: [] }>()
const mine = ref<MemberReview>()
const loading = ref(true)
const busy = ref(false)
const error = ref('')
const success = ref('')
const rating = ref(0)
const content = ref('')
const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

function formatDate(value: string) {
  return formatter.format(new Date(value)).replaceAll('/', '-')
}
async function load() {
  loading.value = true
  error.value = ''
  try {
    const reviews = await listMyReviews()
    mine.value = reviews.find(item => String(item.orderId) === String(props.orderId))
  } catch (e) { error.value = memberError(e) }
  finally { loading.value = false }
}
async function submit() {
  if (busy.value || !rating.value || !content.value.trim()) return
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    mine.value = await reviewOrder(props.orderId, { rating: rating.value, content: content.value.trim() })
    success.value = '评价已提交，积分按本单实收入账。'
    emit('reviewed')
  } catch (e) { error.value = memberError(e) }
  finally { busy.value = false }
}
watch(() => props.orderId, () => {
  mine.value = undefined
  rating.value = 0
  content.value = ''
  success.value = ''
  void load()
}, { immediate: true })
</script>

<template>
  <section class="box order-review">
    <h3><DriveIcon name="tag" />订单评价</h3>
    <p v-if="loading" class="sub">正在查询评价…</p>
    <template v-else-if="mine">
      <p v-if="success" class="success" role="status">{{ success }}</p>
      <div class="stars" :aria-label="mine.rating + ' 星'">
        <span v-for="n in 5" :key="n" :class="{ on: n <= mine.rating }" aria-hidden="true">★</span>
        <b>{{ mine.rating }} 分</b>
      </div>
      <p class="content">{{ mine.content }}</p>
      <p class="sub">{{ formatDate(mine.createdAt) }} 已评价 · 每笔订单只能评价一次，积分已按本单实收入账。</p>
    </template>
    <template v-else>
      <p class="sub">已结算的本人订单可评价一次，提交后不可修改。评价成功按本单实收每满 1 元积 1 分（向下取整）。</p>
      <form class="review-form" @submit.prevent="submit">
        <fieldset class="rating-pick">
          <legend>总体评分</legend>
          <button v-for="n in 5" :key="n" type="button" class="star" :class="{ on: n <= rating }"
            :aria-pressed="rating === n" :aria-label="n + ' 星'" :disabled="busy" @click="rating = n">★</button>
          <span class="sub">{{ rating ? rating + ' 星' : '请选择 1～5 星' }}</span>
        </fieldset>
        <label>评价内容
          <textarea v-model="content" rows="3" maxlength="500" :disabled="busy"
            placeholder="说说车辆状况、取还车流程或门店服务……" />
        </label>
        <p class="sub">还可输入 {{ 500 - content.length }} 字</p>
        <p v-if="error" role="alert" class="error">{{ error }}</p>
        <button class="go" :disabled="busy || !rating || !content.trim()">
          {{ busy ? '正在提交…' : '提交评价' }}
        </button>
      </form>
    </template>
  </section>
</template>

<style scoped>
.order-review h3 { display:flex; align-items:center; gap:8px; }
.order-review .success { color:#087443; font-weight:600; }
.order-review .error { color:#b93c2a; }
.stars,.rating-pick { display:flex; align-items:center; gap:4px; flex-wrap:wrap; }
.stars span,.star { font-size:22px; line-height:1; color:#cbd5e1; }
.stars span.on,.star.on { color:#f5a623; }
.stars b { margin-left:8px; font-size:15px; color:#26364f; }
.content { white-space:pre-wrap; overflow-wrap:anywhere; }
.review-form { display:grid; gap:10px; margin-top:14px; }
.rating-pick { border:0; padding:0; margin:0; }
.rating-pick legend { padding:0; font-weight:700; margin-bottom:4px; }
.star { background:none; border:0; padding:0 2px; cursor:pointer; }
.star:disabled { cursor:default; opacity:.7; }
.review-form label { display:grid; gap:6px; font-weight:700; }
.review-form textarea { width:100%; }
</style>
