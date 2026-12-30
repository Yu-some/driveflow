<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSession } from '../../../stores/session'
import { updateProfile, userError } from '../../../api/user'
import DriveIcon from '../../../components/DriveIcon.vue'
import { getDriverLicense, type DriverLicense, type LicenseStatus } from '../../../api/license'

const license = ref<DriverLicense>()
const failed = ref(false)
const labels: Record<LicenseStatus, [string, string]> = {
  MISSING: ['未认证', '去认证'],
  PENDING_REVIEW: ['审核中', '查看进度'],
  VERIFIED: ['已认证', '查看认证'],
  REJECTED: ['未通过', '重新提交'],
  EXPIRED: ['已过期', '更新认证'],
}
onMounted(async () => {
  if (session.user?.role !== 'USER') return
  try { license.value = await getDriverLicense() }
  catch { failed.value = true }
})

const router = useRouter()
const route = useRoute()
const session = useSession()
const bookingReturn = computed(() => {
  const value = route.query.return
  return typeof value === 'string' && value.startsWith('/portal/book') ? value : ''
})
const form = reactive({
  nickname: session.user?.nickname ?? '',
  phone: session.user?.phone ?? '',
})
const busy = ref(false)
const error = ref('')
const success = ref('')

async function save() {
  if (busy.value) return
  error.value = success.value = ''
  const nickname = form.nickname.trim()
  const phone = form.phone.trim()
  if (!nickname || nickname.length > 40) {
    error.value = '昵称须为 1 至 40 个字符。'
    return
  }
  if (phone.length > 24) {
    error.value = '联系电话不能超过 24 个字符。'
    return
  }
  busy.value = true
  try {
    const updated = await updateProfile({ nickname, phone })
    session.setUser(updated)
    form.nickname = updated.nickname
    form.phone = updated.phone ?? ''
    success.value = '个人资料已保存。'
  } catch (e) {
    error.value = userError(e)
  } finally {
    busy.value = false
  }
}
function backToBooking() {
  if (bookingReturn.value) router.push(bookingReturn.value)
}
</script>

<template>
  <div class="wrap">
    <div class="split title">
      <h2>个人资料</h2>
      <button class="soft" @click="router.push('/portal/orders')">查看我的订单</button>
    </div>
    <section v-if="bookingReturn" class="box booking-return" role="status">
      <div class="split">
        <div>
          <strong>正在办理驾驶资格认证</strong>
          <p class="sub">提交或更新资料后，可直接返回预约；车型、门店和取还时间会保留，并重新检查库存与报价。</p>
        </div>
        <button class="go" type="button" @click="backToBooking">返回预约并刷新</button>
      </div>
    </section>
    <div class="profile-grid">
      <section class="box identity">
        <div class="avatar-large"><DriveIcon name="person" /></div>
        <h3>{{ session.user?.nickname }}</h3>
        <p class="sub">@{{ session.user?.username }}</p>
        <dl>
          <div><dt>账号角色</dt><dd>{{ session.user?.role === 'ADMIN' ? '门店管理员' : '普通租车用户' }}</dd></div>
          <div><dt>账号状态</dt><dd><span class="pill active">{{ session.user?.status === 'ACTIVE' ? '正常使用' : '已停用' }}</span></dd></div>
          <div><dt>账号编号</dt><dd>{{ session.user?.id }}</dd></div>
        </dl>
        <div v-if="session.user?.role === 'USER'" class="qualification">
          <div class="split">
            <b>驾驶资格认证</b>
            <span v-if="license" class="pill" :class="{active: license.status === 'VERIFIED'}">{{ labels[license.status][0] }}</span>
            <span v-else class="sub">{{ failed ? '暂时无法获取状态' : '查询中…' }}</span>
          </div>
          <p v-if="license?.license" class="sub">{{ license.license.licenseClass }} · 有效期至 {{ license.license.validUntil }}</p>
          <RouterLink :to="{path:'/portal/license', query:bookingReturn ? {return:bookingReturn, licenseUpdate:route.query.licenseUpdate} : {}}">
            {{ license ? labels[license.status][1] : '查看认证' }} ›
          </RouterLink>
        </div>
        <p class="note">账号、角色和状态由门店统一管理，个人资料页只能修改昵称与联系电话。</p>
      </section>
      <form class="box profile-form" @submit.prevent="save">
        <h3><DriveIcon name="person" />编辑资料</h3>
        <label for="profile-nickname">昵称</label>
        <input id="profile-nickname" v-model="form.nickname" maxlength="40" autocomplete="nickname" required
               @input="error = success = ''">
        <p class="sub">显示在订单、审批与站内消息中，不能为空白。</p>
        <label for="profile-phone">联系电话</label>
        <input id="profile-phone" v-model="form.phone" maxlength="24" autocomplete="tel"
               inputmode="tel" placeholder="留空可清除已保存的电话" @input="error = success = ''">
        <p class="sub">最多 24 个字符；后台账号列表仅脱敏显示，变更摘要也不会写入完整号码。</p>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-else-if="success" class="success" role="status">{{ success }}</p>
        <div class="actions">
          <button class="go" type="submit" :disabled="busy">{{ busy ? '正在保存…' : '保存修改' }}</button>
          <button class="soft" type="button" @click="router.push('/portal')">返回首页</button>
        </div>
      </form>
      <section v-if="session.user?.role === 'USER'" class="box member-entry">
        <div class="split">
          <h3><DriveIcon name="coins" />会员中心</h3>
          <button class="soft" type="button" @click="router.push('/portal/member')">查看积分与评价</button>
        </div>
        <p class="sub">查看积分明细、收藏车辆、订单评价与券包。已结算订单评价成功后，按订单实收每满 1 元积 1 分。</p>
      </section>
    </div>
  </div>
</template>

<style scoped>
.qualification { padding:12px 14px; text-align:left; border-radius:10px; background:#f5f8fd }
.qualification p { margin-top:5px }
.qualification a { display:inline-block; margin-top:6px; font-size:14px; font-weight:600; color:#075ecc; text-decoration:none }
.qualification a:hover { text-decoration:underline }
.profile-grid { display:grid; grid-template-columns:minmax(260px,.72fr) minmax(0,1.4fr); gap:22px; align-items:start; }
.identity { text-align:center; }
.identity h3 { font-size:22px; margin-top:6px; }
.avatar-large { width:76px; height:76px; border-radius:50%; display:grid; place-items:center; margin:0 auto 12px;
  color:white; background:linear-gradient(145deg,#459bff,#005bdf); box-shadow:0 8px 20px #086bfa33; }
.avatar-large .icon { width:38px; height:38px; }
.identity dl { text-align:left; margin:22px 0 0; display:grid; gap:12px; }
.identity dl div { display:flex; justify-content:space-between; align-items:center; gap:12px; border-top:1px solid var(--line); padding-top:12px; }
.identity dt { color:var(--muted); }
.identity dd { margin:0; font-weight:600; overflow-wrap:anywhere; }
.profile-form h3 { display:flex; align-items:center; gap:8px; }
.profile-form label { margin-top:2px; font-weight:700; color:#0c1a33; }
.profile-form input { margin-bottom:6px; }
.profile-form .sub { margin-bottom:18px; }
.actions { display:flex; gap:10px; margin-top:20px; flex-wrap:wrap; }
.error, .success { min-height:24px; font-size:14px; }
.success { color:#087443; font-weight:600; }
.pill { border-radius:20px; padding:4px 11px; font-size:13px; font-weight:700; }
.pill.active { color:#0b7949; background:#e5f8ef; }
.member-entry { grid-column:1/-1; }
.booking-return { margin-bottom:18px; }
@media(max-width:800px) { .profile-grid { grid-template-columns:1fr; } }
</style>
