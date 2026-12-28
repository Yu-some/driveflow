<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import type { Page } from '../../../api/order'
import {
  adminNews, categoryLabels, createNews, formatDateTime, fromDateTimeInput, newsError,
  newsStatusLabels, toDateTimeInput, updateNews,
  type News, type NewsCategory, type NewsPatch, type NewsStatus,
} from '../../../api/news'

const data = ref<Page<News>>()
const page = ref(1)
const loading = ref(false)
const error = ref('')
const notice = ref('')
let latest = 0

async function load(index = 1) {
  const token = ++latest
  page.value = index
  loading.value = true
  error.value = ''
  try {
    const result = await adminNews(index, 10)
    if (token === latest) data.value = result
  } catch (e) {
    if (token === latest) error.value = newsError(e)
  } finally {
    if (token === latest) loading.value = false
  }
}
onMounted(() => void load())

function statusClass(status: NewsStatus) {
  return status === 'PUBLISHED' ? 'published' : status === 'WITHDRAWN' ? 'withdrawn' : 'draft'
}
function windowText(item: News) {
  if (!item.publishAt) return '尚未设置发布时间'
  return formatDateTime(item.publishAt) + ' 至 ' + (item.expireAt ? formatDateTime(item.expireAt) : '不限期')
}
function isLive(item: News) {
  if (item.status !== 'PUBLISHED' || !item.publishAt) return false
  const now = Date.now()
  return Date.parse(item.publishAt) <= now && (!item.expireAt || Date.parse(item.expireAt) > now)
}

const editDialog = ref<HTMLDialogElement>()
const editingId = ref<string>()
const editingStatus = ref<NewsStatus>()
const form = reactive({
  title: '', body: '', category: 'NEWS' as NewsCategory, publishAt: '', expireAt: '',
})
const formError = ref('')
const saving = ref(false)
const isEditing = computed(() => !!editingId.value)
const isPublished = computed(() => editingStatus.value === 'PUBLISHED')

function openCreate() {
  editingId.value = undefined
  editingStatus.value = undefined
  form.title = form.body = ''
  form.category = 'NEWS'
  form.publishAt = form.expireAt = ''
  formError.value = ''
  editDialog.value?.showModal()
}
function openEdit(item: News) {
  editingId.value = item.id
  editingStatus.value = item.status
  form.title = item.title
  form.body = item.body
  form.category = item.category
  form.publishAt = toDateTimeInput(item.publishAt)
  form.expireAt = toDateTimeInput(item.expireAt)
  formError.value = ''
  editDialog.value?.showModal()
}

function readForm() {
  formError.value = ''
  const title = form.title.trim()
  const body = form.body.trim()
  if (!title || title.length > 120) {
    formError.value = '标题须为 1 至 120 个字符。'
    return
  }
  if (!body) {
    formError.value = '正文不能为空。'
    return
  }
  const publishAt = fromDateTimeInput(form.publishAt)
  const expireAt = fromDateTimeInput(form.expireAt)
  if (expireAt && !publishAt) {
    formError.value = '填写到期时间前，请先填写发布时间。'
    return
  }
  if (publishAt && expireAt && Date.parse(expireAt) <= Date.parse(publishAt)) {
    formError.value = '到期时间必须晚于发布时间。'
    return
  }
  return { title, body, publishAt, expireAt }
}

async function save() {
  if (saving.value) return
  const value = readForm()
  if (!value) return
  if (isPublished.value && !value.publishAt) {
    formError.value = '已发布资讯必须保留发布时间；要停止展示请使用“撤下”。'
    return
  }
  saving.value = true
  try {
    if (!editingId.value) {
      const created = await createNews({ title: value.title, body: value.body, category: form.category })
      editingId.value = created.id
      editingStatus.value = created.status
      if (value.publishAt || value.expireAt) {
        await updateNews(created.id, { publishAt: value.publishAt, expireAt: value.expireAt })
      }
      notice.value = '资讯已保存为草稿。'
    } else {
      const patch: NewsPatch = {
        title: value.title, body: value.body, publishAt: value.publishAt, expireAt: value.expireAt,
      }
      await updateNews(editingId.value, patch)
      notice.value = isPublished.value ? '已发布资讯的内容与发布窗口已更新。' : '草稿内容已保存。'
    }
    editDialog.value?.close()
    await load(page.value)
  } catch (e) {
    formError.value = newsError(e)
    if (editingId.value) void load(page.value)
  } finally {
    saving.value = false
  }
}

async function publish() {
  if (saving.value) return
  const value = readForm()
  if (!value) return
  if (!value.publishAt) {
    formError.value = '发布前必须填写发布时间。'
    return
  }
  saving.value = true
  try {
    if (!editingId.value) {
      const created = await createNews({ title: value.title, body: value.body, category: form.category })
      editingId.value = created.id
      editingStatus.value = created.status
    }
    const saved = await updateNews(editingId.value, {
      title: value.title, body: value.body, status: 'PUBLISHED',
      publishAt: value.publishAt, expireAt: value.expireAt,
    })
    editingStatus.value = saved.status
    notice.value = value.publishAt && Date.parse(value.publishAt) > Date.now()
      ? '资讯已定时发布，用户端将在发布时间后自动可见。' : '资讯已发布，用户端现在可查看。'
    editDialog.value?.close()
    await load(page.value)
  } catch (e) {
    formError.value = newsError(e)
    if (editingId.value) void load(page.value)
  } finally {
    saving.value = false
  }
}

const withdrawDialog = ref<HTMLDialogElement>()
const withdrawTarget = ref<News>()
const withdrawing = ref(false)
const withdrawError = ref('')
function askWithdraw(item: News) {
  withdrawTarget.value = item
  withdrawError.value = ''
  withdrawDialog.value?.showModal()
}
async function withdraw() {
  const target = withdrawTarget.value
  if (!target || withdrawing.value) return
  withdrawing.value = true
  withdrawError.value = ''
  try {
    await updateNews(target.id, { status: 'WITHDRAWN' })
    withdrawDialog.value?.close()
    notice.value = `已撤下《${target.title}》，用户端立即不可见。`
    await load(page.value)
  } catch (e) {
    withdrawError.value = newsError(e)
  } finally {
    withdrawing.value = false
  }
}
</script>

<template>
  <div class="wrap">
    <div class="split title">
      <div>
        <h2>资讯管理</h2>
        <p class="sub">维护新闻与优惠活动。公开列表与详情使用同一发布窗口，草稿、未生效、已到期和已撤下内容均不对外返回正文。</p>
      </div>
      <div class="row">
        <button class="soft" @click="load(page)">刷新</button>
        <button class="go" @click="openCreate">新建资讯</button>
      </div>
    </div>
    <p v-if="error" class="note warning" role="alert">{{ error }}</p>
    <p v-if="notice" class="note success-note" role="status">{{ notice }}</p>
    <section class="box">
      <p v-if="!data && loading" class="empty">正在加载资讯…</p>
      <div v-else-if="!data || !data.items.length" class="empty">
        暂无资讯，点击右上角“新建资讯”创建第一篇草稿。
      </div>
      <template v-else>
        <div class="scroll">
          <table>
            <thead>
              <tr><th>标题与正文摘要</th><th>分类</th><th>发布状态</th><th>发布窗口（北京时间）</th><th>操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="item in data.items" :key="item.id">
                <td class="news-cell">
                  <strong>{{ item.title }}</strong>
                  <p class="excerpt">{{ item.body }}</p>
                </td>
                <td><span class="category">{{ categoryLabels[item.category] }}</span></td>
                <td>
                  <span class="pill" :class="statusClass(item.status)">{{ newsStatusLabels[item.status] }}</span>
                  <small v-if="isLive(item)" class="live">当前生效</small>
                </td>
                <td class="window">{{ windowText(item) }}</td>
                <td class="actions">
                  <button class="soft" @click="openEdit(item)">{{ item.status === 'PUBLISHED' ? '编辑' : '编辑 / 发布' }}</button>
                  <button v-if="item.status === 'PUBLISHED'" class="line" @click="askWithdraw(item)">撤下</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="split pager">
          <span class="sub">共 {{ data.total }} 条资讯，当前第 {{ page }} 页</span>
          <div class="row">
            <button class="soft" :disabled="loading || page === 1" @click="load(page - 1)">上一页</button>
            <button class="soft" :disabled="loading || page * 10 >= data.total" @click="load(page + 1)">下一页</button>
          </div>
        </div>
      </template>
    </section>

    <dialog ref="editDialog" class="news-dialog" aria-labelledby="news-edit-title" @close="editingId = undefined; editingStatus = undefined">
      <form @submit.prevent="save">
        <div class="split">
          <h3 id="news-edit-title">{{ isEditing ? '编辑资讯' : '新建资讯' }}</h3>
          <button type="button" class="line" @click="editDialog?.close()">收起</button>
        </div>
        <label for="news-title">标题</label>
        <input id="news-title" v-model="form.title" maxlength="120" placeholder="1～120 个字符" required />
        <label for="news-category">分类</label>
        <select id="news-category" v-model="form.category" :disabled="isEditing">
          <option value="NEWS">新闻资讯</option>
          <option value="PROMOTION">优惠活动</option>
        </select>
        <p v-if="isEditing" class="sub">分类在创建后不可修改；活动文案不会改变任何计价规则或报价。</p>
        <label for="news-body">正文（纯文本）</label>
        <textarea id="news-body" v-model="form.body" rows="8" placeholder="请输入正文，最多 60,000 字节" required></textarea>
        <div class="time-grid">
          <div>
            <label for="news-publish">发布时间（可选，发布时必填）</label>
            <input id="news-publish" v-model="form.publishAt" type="datetime-local" />
          </div>
          <div>
            <label for="news-expire">到期时间（可选）</label>
            <input id="news-expire" v-model="form.expireAt" type="datetime-local" />
          </div>
        </div>
        <p class="sub">按北京时间解释输入；到期留空表示不限期。<b>发布时间之前</b>或<b>到期时刻起</b>用户端均不可见。</p>
        <p class="sub" v-if="isPublished">当前已发布：请保留发布时间。要立即停止展示请使用列表中的“撤下”。</p>
        <p v-if="formError" class="error" role="alert">{{ formError }}</p>
        <div class="dialog-actions">
          <button class="go" type="submit" :disabled="saving">{{ saving ? '正在保存…' : isEditing ? '保存修改' : '保存草稿' }}</button>
          <button v-if="!isPublished" class="on" type="button" :disabled="saving" @click="publish">
            {{ editingStatus === 'WITHDRAWN' ? '重新发布' : '发布' }}
          </button>
          <button class="soft" type="button" @click="editDialog?.close()">取消</button>
        </div>
      </form>
    </dialog>

    <dialog ref="withdrawDialog" class="news-dialog narrow" aria-labelledby="news-withdraw-title" @close="withdrawTarget = undefined">
      <form v-if="withdrawTarget" @submit.prevent="withdraw">
        <h3 id="news-withdraw-title">确认撤下这篇资讯？</h3>
        <p>《{{ withdrawTarget.title }}》撤下后，公开列表与详情会立即不可见；记录仍保留在后台，可编辑后重新发布。</p>
        <p v-if="withdrawError" class="error" role="alert">{{ withdrawError }}</p>
        <div class="dialog-actions">
          <button class="go" type="submit" :disabled="withdrawing">{{ withdrawing ? '正在撤下…' : '确认撤下' }}</button>
          <button class="soft" type="button" @click="withdrawDialog?.close()">取消</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.news-dialog { width:min(720px,94%); max-height:92dvh; overflow:auto; box-shadow:0 18px 50px #102b4d40; }
.news-dialog.narrow { width:min(480px,94%); }
.news-dialog h3 { font-size:20px; }
.news-dialog label { margin-top:15px; font-weight:700; color:#1b2b42; }
.news-dialog label+input, .news-dialog label+select, .news-dialog label+textarea { margin-top:7px; }
.news-dialog textarea { resize:vertical; min-height:160px; line-height:1.65; }
.news-dialog .sub { margin-top:7px; }
.time-grid { display:grid; grid-template-columns:1fr 1fr; gap:16px; }
.dialog-actions { display:flex; gap:10px; flex-wrap:wrap; margin-top:12px; }
.news-cell { min-width:250px; white-space:normal; }
.excerpt { margin-top:5px; max-width:420px; color:var(--muted); font-size:13px; display:-webkit-box;
  -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; }
.category { font-weight:600; }
.pill { display:inline-block; border-radius:20px; padding:4px 11px; font-size:13px; font-weight:700; }
.pill.published { color:#0b7949; background:#e5f8ef; }
.pill.draft { color:#80600a; background:#fff4d7; }
.pill.withdrawn { color:#55677f; background:#edf2f8; }
.live { display:block; margin-top:5px; color:#0b7949; font-size:12px; }
.window { white-space:normal; min-width:195px; font-size:13px; }
.actions { white-space:nowrap; }
.actions button { padding:7px 12px; }
.pager { margin-top:16px; }
.success-note { background:#e5f8ef; color:#0b6942; margin-bottom:12px; }
.warning { background:#fff4e5; color:#9a4a0a; margin-bottom:12px; }
@media(max-width:800px) {
  thead { display:none; }
  tr { display:grid; grid-template-columns:1fr auto; gap:5px 10px; border-bottom:1px solid var(--line); padding:12px 0; }
  td { border:0; padding:3px 0; }
  td.news-cell { grid-column:1/-1; min-width:0; }
  .window { grid-column:1/-1; min-width:0; }
  td.actions { grid-column:1/-1; display:flex; gap:8px; margin-top:6px; }
  .time-grid { grid-template-columns:1fr; gap:0; }
}
</style>
