<script setup lang="ts">
import { ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElButton, ElInput } from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/theme-chalk/base.css'
import { User, Lock, Right } from '@element-plus/icons-vue'
import { useSession } from '../stores/session'
import BrandMark from '../components/BrandMark.vue'
import ServiceStatus from '../components/ServiceStatus.vue'

const session = useSession()
const username = ref('')
const password = ref('')
const busy = ref(false)
const message = ref(useRoute().query.expired ? '登录已过期，请重新登录' : '')

async function submit() {
  if (busy.value) return
  if (!username.value.trim() || !password.value) {
    message.value = '请输入手机号/账号和密码'
    return
  }
  message.value = ''
  busy.value = true
  try {
    await session.signIn(username.value.trim(), password.value)
  } catch (e) {
    message.value = e instanceof Error ? e.message : '登录失败，请重试'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="login">
    <header><div class="wrap split"><BrandMark /><ServiceStatus /></div></header>
    <main>
      <section class="scene">
        <div class="slogan">
          <h1>随心租车 · <em>畅行无忧</em></h1>
          <p>从预约到还车，随时查看每一步进度。</p>
        </div>
      </section>
      <form class="login-form" @submit.prevent="submit">
        <h2>欢迎登录</h2>
        <p>租车用户和门店管理员共用此入口</p>
        <label for="username">手机号 / 账号</label>
        <ElInput id="username" v-model="username" :prefix-icon="User" placeholder="用户请输入手机号，管理员请输入账号"
                 autocomplete="username" maxlength="40" />
        <label for="password">密码</label>
        <ElInput id="password" v-model="password" type="password" show-password :prefix-icon="Lock"
                 placeholder="请输入密码" autocomplete="current-password" maxlength="72" />
        <div class="error" aria-live="polite">{{ message }}</div>
        <ElButton type="primary" native-type="submit" :loading="busy">
          {{ busy ? '正在登录' : '登 录' }} <Right v-if="!busy" />
        </ElButton>
        <p class="switch">还没有账号？<RouterLink to="/register">注册普通用户</RouterLink></p>
        <p class="switch peek"><RouterLink to="/portal/news">先浏览已发布资讯</RouterLink></p>
        <small>登录后将根据账号权限进入对应工作区</small>
      </form>
    </main>
    <footer class="wrap split sub">多门店取还 <span>DriveFlow　·　驭途出行</span></footer>
  </div>
</template>
<style scoped>
.login { min-height:100dvh; display:flex; flex-direction:column; }
header .wrap { height:64px; }
main { display:grid; grid-template-columns: 1.45fr 1fr; width:min(1120px,94%); margin:auto; background:white;
  border:1px solid var(--line); border-radius:20px; overflow:hidden; box-shadow:var(--shadow); }
.scene { padding:50px 7%; background:linear-gradient(#e6f4ff 13%,transparent 55%),url(../assets/coast.webp) 85% bottom/auto 83% no-repeat; }
.slogan p, .login-form p { margin-top:10px; }
.login-form { padding:clamp(28px,4vw,60px); --el-color-primary:var(--blue); --el-border-radius-base:10px; }
.login-form label { margin:20px 0 5px; font-weight:600; }
.login-form :deep(.el-input__wrapper) { min-height:48px; }
.login-form :deep(.el-input__inner) { border:0; padding:0; min-height:0; }
.login-form .el-button { height:46px; width:100%; font-size:16px; }
.login-form svg { width:18px; margin-left:12px; }
.login-form small { display:block; margin-top:16px; color:var(--muted); text-align:center; }
.switch { text-align:center; font-size:14px; }
.switch a { color:var(--blue); font-weight:600; text-decoration:none; }
.peek { margin-top:6px; font-size:13px; }
.peek a { font-weight:500; }
.error { min-height:42px; font-size:13px; }
@media(max-width:800px) {
  main { grid-template-columns:1fr; margin:18px auto; max-width:520px; }
  .scene { height:200px; padding:18px; background-size:100% 100%,cover; }
  .slogan p { display:none; }
}
</style>
