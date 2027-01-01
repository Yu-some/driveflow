<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import type { Page } from '../../../api/order'
import type { User } from '../../../api/session'
import { useSession } from '../../../stores/session'
import { listUsers, maskPhone, updateUser, userError, type AdminUserPatch } from '../../../api/user'
import { listUserLicenseStatuses, type UserLicenseBrief } from '../../../api/license'

import { request } from '../../../api/client'
import { useStores } from '../../../api/stores'
const { stores } = useStores()
async function assign(user: User, event: Event) {
  const select = event.target as HTMLSelectElement
  const storeId = Number(select.value) || null
  select.value = String(user.storeId || '')
  if (!confirm('确认变更 ' + user.username + ' 的门店权限并使旧会话失效？')) return
  try {
    await request('/admin/store-managers', { method:'POST', body:JSON.stringify({ userId:user.id, storeId }) })
    await load(page.value)
  } catch (e) { error.value = userError(e) }
}
const session = useSession()
const username = ref('')
const status = ref<'' | 'ACTIVE' | 'DISABLED'>('')
const page = ref(1)
const data = ref<Page<User>>()
const loading = ref(false)
const error = ref('')
const notice = ref('')
const licenseStatuses = ref<Record<string, UserLicenseBrief>>({})
let latest = 0

async function load(index = 1) {
  const token = ++latest
  page.value = index
  loading.value = true
  error.value = ''
  try {
    const result = await listUsers({ username: username.value, status: status.value, page: index, size: 10 })
    if (token === latest) data.value = result
    const userIds = result.items.filter(user => user.role === 'USER').map(user => user.id)
    if (userIds.length) {
      try {
        const briefs = await listUserLicenseStatuses(userIds)
        if (token === latest) licenseStatuses.value = Object.fromEntries(briefs.map(item => [String(item.userId), item]))
      } catch {
        if (token === latest) licenseStatuses.value = {}
      }
    } else if (token === latest) {
      licenseStatuses.value = {}
    }
  } catch (e) {
    if (token === latest) error.value = userError(e)
  } finally {
    if (token === latest) loading.value = false
  }
}
onMounted(() => void load())

function search() {
  notice.value = ''
  void load(1)
}
function reset() {
  username.value = ''
  status.value = ''
  notice.value = ''
  void load(1)
}
function roleLabel(role: string) {
  return role === 'ADMIN' ? '门店管理员' : '普通用户'
}
const licenseLabels: Record<string, string> = {
  MISSING: '未提交', PENDING_REVIEW: '审核中', VERIFIED: '已认证', REJECTED: '已拒绝', EXPIRED: '已过期',
}
function licenseOf(userId: string) { return licenseStatuses.value[userId] }
function licenseLabel(userId: string) {
  const item = licenseOf(userId)
  return item ? licenseLabels[item.status] || item.status : '…'
}
function licenseTone(userId: string) {
  const status = licenseOf(userId)?.status
  return status === 'VERIFIED' ? 'ok' : status === 'PENDING_REVIEW' ? 'wait'
    : status === 'REJECTED' || status === 'EXPIRED' ? 'bad' : 'neutral'
}
function licenseHint(userId: string) {
  const item = licenseOf(userId)
  if (!item?.validUntil) return ''
  if (item.status === 'EXPIRED') return '已过期 ' + item.validUntil
  if (item.status === 'VERIFIED') {
    const days = Math.ceil((new Date(item.validUntil + 'T23:59:59+08:00').getTime() - Date.now()) / 86400000)
    return days <= 30 ? '即将到期 ' + item.validUntil : '有效期至 ' + item.validUntil
  }
  return '申请有效期至 ' + item.validUntil
}
function isSelf(user: User) {
  return user.id === session.user?.id
}

const editDialog = ref<HTMLDialogElement>()
const editing = ref<User>()
const editError = ref('')
const saving = ref(false)
const editForm = reactive<{ nickname: string; phone: string; status: 'ACTIVE' | 'DISABLED' }>({
  nickname: '', phone: '', status: 'ACTIVE',
})
function openEdit(user: User) {
  editing.value = user
  editForm.nickname = user.nickname
  editForm.phone = user.phone ?? ''
  editForm.status = user.status === 'DISABLED' ? 'DISABLED' : 'ACTIVE'
  editError.value = ''
  editDialog.value?.showModal()
}
async function saveEdit() {
  const target = editing.value
  if (!target || saving.value) return
  const nickname = editForm.nickname.trim()
  const phone = editForm.phone.trim()
  if (!nickname || nickname.length > 40) {
    editError.value = '昵称须为 1 至 40 个字符。'
    return
  }
  if (phone.length > 24) {
    editError.value = '联系电话不能超过 24 个字符。'
    return
  }
  const patch: AdminUserPatch = { nickname, phone }
  if (!isSelf(target)) patch.status = editForm.status
  saving.value = true
  editError.value = ''
  try {
    const updated = await updateUser(target.id, patch)
    if (isSelf(target)) session.setUser(updated)
    editDialog.value?.close()
    notice.value = `已保存账号 ${updated.username} 的资料。`
    await load(page.value)
  } catch (e) {
    editError.value = userError(e)
  } finally {
    saving.value = false
  }
}

const confirmDialog = ref<HTMLDialogElement>()
const confirmTarget = ref<User>()
const confirmError = ref('')
const changing = ref(false)
function askToggle(user: User) {
  confirmTarget.value = user
  confirmError.value = ''
  confirmDialog.value?.showModal()
}
async function toggleStatus() {
  const target = confirmTarget.value
  if (!target || changing.value) return
  changing.value = true
  confirmError.value = ''
  try {
    const next = target.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
    const updated = await updateUser(target.id, { status: next })
    confirmDialog.value?.close()
    notice.value = next === 'DISABLED'
      ? `已停用 ${updated.username}，其旧会话已失效，历史订单保留。`
      : `已启用 ${updated.username}，请通知用户重新登录。`
    await load(page.value)
  } catch (e) {
    confirmError.value = userError(e)
  } finally {
    changing.value = false
  }
}
</script>

<template>
  <div class="wrap">
    <div class="split title">
      <div>
        <h2>账号管理</h2>
        <p class="sub">按手机号 / 用户名或状态查询，维护昵称、电话及启停状态。停用仅阻止登录和使用，不会删除历史订单；驾驶资格列显示模拟证件状态与到期提示，材料审核见「驾驶资格审核」页。</p>
      </div>
      <button class="soft" @click="load(page)">刷新列表</button>
    </div>
    <form class="box filters" @submit.prevent="search">
      <label>手机号 / 用户名<input v-model="username" maxlength="40" placeholder="支持包含匹配" /></label>
      <label>账号状态
        <select v-model="status">
          <option value="">全部状态</option>
          <option value="ACTIVE">正常</option>
          <option value="DISABLED">已停用</option>
        </select>
      </label>
      <div class="filter-actions">
        <button class="go" type="submit" :disabled="loading">查询</button>
        <button class="soft" type="button" @click="reset">重置</button>
      </div>
    </form>
    <p v-if="error" class="note warning" role="alert">{{ error }}</p>
    <p v-if="notice" class="note success-note" role="status">{{ notice }}</p>
    <section class="box">
      <p v-if="!data && loading" class="empty">正在查询账号…</p>
      <div v-else-if="!data || !data.items.length" class="empty">没有符合条件的账号。</div>
      <template v-else>
        <div class="scroll">
          <table>
            <thead>
              <tr><th>用户</th><th>昵称</th><th>联系电话</th><th>角色</th><th>状态</th><th>驾驶资格</th><th>操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="user in data.items" :key="user.id">
                <td><strong>{{ user.username }}</strong><small class="sub block">编号 {{ user.id }}</small></td>
                <td>{{ user.nickname }}</td>
                <td>{{ maskPhone(user.phone) }}</td>
                <td v-if="user.role === 'ADMIN' && !user.storeId">总部管理员</td>
                <td v-else><select :value="user.storeId || ''" aria-label="分配门店管理权限" @change="assign(user,$event)">
                  <option value="">普通用户</option>
                  <option v-for="s in stores" :key="s.id" :value="s.id">{{ s.name }}管理员</option>
                </select></td>
                <td><span class="pill" :class="user.status === 'ACTIVE' ? 'active' : 'off'">
                  {{ user.status === 'ACTIVE' ? '正常' : '已停用' }}</span></td>
                <td>
                  <template v-if="user.role === 'USER'">
                    <span class="pill" :class="licenseTone(user.id)">{{ licenseLabel(user.id) }}</span>
                    <small v-if="licenseHint(user.id)" class="sub block">{{ licenseHint(user.id) }}</small>
                  </template>
                  <span v-else class="sub">—</span>
                </td>
                <td class="actions">
                  <button class="soft" @click="openEdit(user)">维护</button>
                  <button class="line" :disabled="isSelf(user)" @click="askToggle(user)">
                    {{ user.status === 'ACTIVE' ? '停用' : '启用' }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="split account-pages">
          <span class="sub">共 {{ data.total }} 个账号，第 {{ page }} / {{ Math.ceil(data.total / 10) }} 页</span>
          <div class="row">
            <button class="soft" :disabled="loading || page === 1" @click="load(page - 1)">上一页</button>
            <button class="soft" :disabled="loading || page * 10 >= data.total" @click="load(page + 1)">下一页</button>
          </div>
        </div>
      </template>
    </section>

    <dialog ref="editDialog" class="manage-dialog" aria-labelledby="user-edit-title" @close="editing = undefined">
      <form v-if="editing" @submit.prevent="saveEdit">
        <div class="split"><h3 id="user-edit-title">维护账号</h3><button type="button" class="line" @click="editDialog?.close()">收起</button></div>
        <p class="note">正在维护 <b>{{ editing.username }}</b>（{{ editing.role === 'ADMIN' && !editing.storeId ? '总部管理员' : roleLabel(editing.role) }}）。用户名和角色不可在此修改。</p>
        <label for="user-edit-nickname">昵称</label>
        <input id="user-edit-nickname" v-model="editForm.nickname" maxlength="40" required />
        <label for="user-edit-phone">联系电话</label>
        <input id="user-edit-phone" v-model="editForm.phone" maxlength="24" placeholder="留空表示清除电话" />
        <label for="user-edit-status">账号状态</label>
        <select id="user-edit-status" v-model="editForm.status" :disabled="isSelf(editing)">
          <option value="ACTIVE">正常</option>
          <option value="DISABLED">已停用</option>
        </select>
        <p v-if="isSelf(editing)" class="sub">不能在这里停用当前登录的管理员账号。</p>
        <p class="sub">停用后旧令牌立即失效；重新启用后用户也须重新登录。变更摘要仅记录脱敏电话。</p>
        <p v-if="editError" class="error" role="alert">{{ editError }}</p>
        <div class="dialog-actions">
          <button class="go" type="submit" :disabled="saving">{{ saving ? '正在保存…' : '保存修改' }}</button>
          <button class="soft" type="button" @click="editDialog?.close()">取消</button>
        </div>
      </form>
    </dialog>

    <dialog ref="confirmDialog" class="manage-dialog confirm-dialog" aria-labelledby="user-toggle-title" @close="confirmTarget = undefined">
      <form v-if="confirmTarget" @submit.prevent="toggleStatus">
        <h3 id="user-toggle-title">{{ confirmTarget.status === 'ACTIVE' ? '确认停用账号？' : '确认重新启用？' }}</h3>
        <p v-if="confirmTarget.status === 'ACTIVE'">
          停用 <b>{{ confirmTarget.username }}</b> 后，该用户的旧令牌立即失效，无法继续登录或操作；
          已有订单、事件和凭证会保留，管理员仍可处理在途订单。
        </p>
        <p v-else>
          启用 <b>{{ confirmTarget.username }}</b> 后，用户须重新登录取得新令牌，旧令牌不会恢复。
        </p>
        <p v-if="confirmError" class="error" role="alert">{{ confirmError }}</p>
        <div class="dialog-actions">
          <button class="go" type="submit" :disabled="changing">
            {{ changing ? '正在处理…' : confirmTarget.status === 'ACTIVE' ? '确认停用' : '确认启用' }}
          </button>
          <button class="soft" type="button" @click="confirmDialog?.close()">取消</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.filters { display:grid; grid-template-columns:minmax(180px,1.2fr) minmax(150px,.7fr) auto; gap:16px; align-items:end; margin-bottom:16px; }
.filter-actions { display:flex; gap:8px; }
.block { display:block; margin-top:2px; }
.pill { display:inline-block; border-radius:20px; padding:4px 11px; font-size:13px; font-weight:700; }
.pill.active { color:#0b7949; background:#e5f8ef; }
.pill.off { color:#9b3a2a; background:#ffede9; }
.pill.ok { color:#0b7949; background:#e5f8ef; }
.pill.wait { color:#9a6400; background:#fff7e6; }
.pill.bad { color:#9b3a2a; background:#ffede9; }
.pill.neutral { color:#5b6b82; background:#eef3fa; }
.actions { white-space:nowrap; }
.actions button { padding:7px 12px; }
.account-pages { margin-top:12px; padding-top:12px; border-top:1px solid var(--line); flex-wrap:wrap; gap:10px; }
.account-pages .row { margin-left:auto; }
.account-pages button:disabled { opacity:.5; cursor:default; }
.success-note { background:#e5f8ef; color:#0b6942; margin-bottom:12px; }
.warning { background:#fff4e5; color:#9a4a0a; margin-bottom:12px; }
.manage-dialog { width:min(560px,94%); max-height:90dvh; overflow:auto; box-shadow:0 18px 50px #102b4d40; }
.manage-dialog h3 { font-size:20px; }
.manage-dialog label { margin-top:16px; font-weight:700; color:#1b2b42; }
.manage-dialog label+input, .manage-dialog label+select { margin-top:7px; }
.dialog-actions { display:flex; gap:10px; margin-top:8px; }
.confirm-dialog { width:min(480px,94%); }
@media(max-width:800px) {
  .filters { grid-template-columns:1fr 1fr; }
  .filter-actions { grid-column:1/-1; }
  .filter-actions button { flex:1; }
  thead { display:none; }
  tr { display:grid; grid-template-columns:1fr auto; gap:4px 10px; border-bottom:1px solid var(--line); padding:12px 0; }
  td { border:0; padding:3px 0; white-space:normal; }
  td:first-child { grid-column:1/-1; }
  td:nth-child(5), td:nth-child(6) { justify-self:start; }
  td.actions { grid-column:1/-1; display:flex; gap:8px; margin-top:6px; }
}
@media(max-width:500px) { .filters { grid-template-columns:1fr; } }
</style>
