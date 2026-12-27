<script setup lang="ts">
import { useSession } from '../../stores/session'
import road from '../../assets/journey.svg'

const session = useSession()
</script>

<template>
  <section class="scene portal">
    <img :src="road" alt="海岸公路">
    <div class="slogan">
      <span class="kicker">天津中心店　/　租车服务</span>
      <h1>你好，{{ session.user?.nickname }}</h1>
      <p>选择租期，核对逐日费用后提交预约。</p>
      <RouterLink class="book" to="/portal/book">预约用车 →</RouterLink>
    </div>
  </section>
  <div class="panel">
    <h2>我的账号</h2>
    <p>登录名　{{ session.user?.username }}</p>
    <p>身份　{{ session.user?.role === 'ADMIN' ? '门店管理员' : '普通租车用户' }}</p>
  </div>
</template>

<style scoped>
.book { display: inline-block; margin-top: 16px; color: var(--accent); font-weight: bold; }
</style>
