<script setup lang="ts">
import { ref } from 'vue'
import { ElButton, ElInput } from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/theme-chalk/base.css'
import { Iphone, Lock, Right, EditPen } from '@element-plus/icons-vue'
import { useSession } from '../stores/session'
import { registerAccount, userError } from '../api/user'
import BrandMark from '../components/BrandMark.vue'
import ServiceStatus from '../components/ServiceStatus.vue'

const session = useSession()
const phone = ref('')
const nickname = ref('')
const password = ref('')
const confirm = ref('')
const busy = ref(false)
const message = ref('')

async function submit() {
  if (busy.value) return
  const name = phone.value.trim()
  const display = nickname.value.trim()
  if (!name || !display) {
    message.value = '请填写手机号和昵称'
    return
  }
  if (!/^1[3-9]\d{9}$/.test(name)) {
    message.value = '请输入正确的 11 位手机号'
    return
  }
  if (!password.value) {
    message.value = '请设置登录密码'
    return
  }
  if (new TextEncoder().encode(password.value).length > 72) {
    message.value = '密码不能超过 72 字节'
    return
  }
  if (password.value !== confirm.value) {
    message.value = '两次输入的密码不一致'
    return
  }
  message.value = ''
  busy.value = true
  let registered = false
  try {
    await registerAccount({ username: name, nickname: display, password: password.value })
    registered = true
    await session.signIn(name, password.value)
  } catch (error) {
    message.value = registered ? '注册成功，但自动登录未成功，请返回登录页登录。' : userError(error)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="register">
    <header><div class="wrap split"><BrandMark /><ServiceStatus /></div></header>
    <main>
      <section class="scene">
        <div class="slogan">
          <h1>加入驭途 · <em>轻松出发</em></h1>
          <p>注册后即可选车、预约，并随时查看审批与还车进度。</p>
        </div>
      </section>
      <form class="register-form" @submit.prevent="submit">
        <h2>创建普通用户账号</h2>
        <p>访客自助注册仅获得租车用户权限，不包含管理入口。</p>
        <p class="sub license-tip">注册后可到个人中心提交模拟驾驶资格；演示仅接受虚构测试样证和虚构号码，不接真实交管、OCR 或身份认证。</p>
        <label for="reg-phone">手机号</label>
        <ElInput id="reg-phone" v-model="phone" :prefix-icon="Iphone" placeholder="请输入 11 位手机号，作为登录账号"
                 autocomplete="tel" inputmode="numeric" maxlength="11" />
        <label for="reg-nickname">昵称</label>
        <ElInput id="reg-nickname" v-model="nickname" :prefix-icon="EditPen" placeholder="用于订单与消息展示"
                 autocomplete="nickname" maxlength="40" />
        <label for="reg-password">密码</label>
        <ElInput id="reg-password" v-model="password" type="password" show-password :prefix-icon="Lock"
                 placeholder="最多 72 字节" autocomplete="new-password" />
        <label for="reg-confirm">确认密码</label>
        <ElInput id="reg-confirm" v-model="confirm" type="password" show-password :prefix-icon="Lock"
                 placeholder="再次输入密码" autocomplete="new-password" />
        <div class="error" aria-live="polite">{{ message }}</div>
        <ElButton type="primary" native-type="submit" :loading="busy">
          {{ busy ? '正在创建账号' : '注册并登录' }} <Right v-if="!busy" />
        </ElButton>
        <small>已有账号？<RouterLink to="/login">返回登录</RouterLink></small>
      </form>
    </main>
    <footer class="wrap split sub">多门店取还 <span>DriveFlow　·　驭途出行</span></footer>
  </div>
</template>

<style scoped>
.register { min-height:100dvh; display:flex; flex-direction:column; }
header .wrap { height:64px; }
main { display:grid; grid-template-columns: 1.35fr 1fr; width:min(1120px,94%); margin:auto; background:white;
  border:1px solid var(--line); border-radius:20px; overflow:hidden; box-shadow:var(--shadow); }
.scene { padding:50px 7%; background:linear-gradient(#e6f4ff 13%,transparent 55%),url(../assets/coast.webp) 85% bottom/auto 83% no-repeat; }
.slogan p, .register-form p { margin-top:10px; }
.register-form { padding:clamp(24px,3vw,44px); --el-color-primary:var(--blue); --el-border-radius-base:10px; }
.register-form label { margin:15px 0 5px; font-weight:600; }
.register-form :deep(.el-input__wrapper) { min-height:44px; }
.register-form :deep(.el-input__inner) { border:0; padding:0; min-height:0; }
.register-form .el-button { height:46px; width:100%; font-size:16px; }
.register-form svg { width:18px; margin-left:12px; }
.register-form small { display:block; margin-top:15px; color:var(--muted); text-align:center; }
.register-form small a { color:var(--blue); font-weight:600; text-decoration:none; }
.license-tip { color:var(--muted); line-height:1.6; }
.error { min-height:34px; padding-top:10px; font-size:13px; }
@media(max-width:800px) {
  main { grid-template-columns:1fr; margin:18px auto; max-width:520px; }
  .scene { height:190px; padding:18px; background-size:100% 100%,cover; }
  .slogan p { display:none; }
}
</style>
