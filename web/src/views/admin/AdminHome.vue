<script setup lang="ts">
import { useSession } from '../../stores/session'

const session = useSession()
const areas = [
  ['车辆与价格', '车辆档案、可租日历与计价规则'],
  ['审批与交接', '预约审核、车辆验收与结算'],
  ['经营分析', '收入、出租率与热门车型'],
]
</script>

<template>
  <div class="panel">
    <span class="kicker">天津中心店　/　{{ session.user?.nickname }}</span>
    <h1>门店工作台</h1>
    <p>当前已开通管理员登录和权限验证。以下业务模块尚未接入。</p>
  </div>
  <div class="areas">
    <section v-for="[title, detail] of areas" :key="title" class="panel">
      <h2>{{ title }}</h2>
      <p>{{ detail }}</p>
    </section>
  </div>
</template>
