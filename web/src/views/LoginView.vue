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
import road from '../assets/journey.svg'

const session = useSession()
const username = ref('')
const password = ref('')
const busy = ref(false)
const message = ref(useRoute().query.expired ? '登录已过期，请重新登录' : '')

async function submit() {
  if (busy.value) return
  if (!username.value.trim() || !password.value) {
    message.value = '请输入账号和密码'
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
    <header><BrandMark /><ServiceStatus /></header>
    <main>
      <section class="scene">
        <img :src="road" alt="青绿色汽车行驶在滨海公路上">
        <div class="slogan">
          <span class="kicker">DRIVEFLOW　 /　汽车租赁</span>
          <h1>下一站，随心出发</h1>
          <p>从预约到还车，随时查看每一步进度。</p>
        </div>
      </section>
      <form class="login-form" @submit.prevent="submit">
        <h2>欢迎登录</h2>
        <p>租车用户和门店管理员共用此入口</p>
        <label for="username">账号</label>
        <ElInput id="username" v-model="username" :prefix-icon="User" placeholder="请输入账号"
                 autocomplete="username" maxlength="40" />
        <label for="password">密码</label>
        <ElInput id="password" v-model="password" type="password" show-password :prefix-icon="Lock"
                 placeholder="请输入密码" autocomplete="current-password" maxlength="72" />
        <div class="error" aria-live="polite">{{ message }}</div>
        <ElButton type="primary" native-type="submit" :loading="busy">
          {{ busy ? '正在登录' : '登 录' }} <Right v-if="!busy" />
        </ElButton>
        <small>登录后将根据账号权限进入对应工作区</small>
      </form>
    </main>
    <footer>天津中心店 <span>DriveFlow　·　驭途汽车租赁</span></footer>
  </div>
</template>
