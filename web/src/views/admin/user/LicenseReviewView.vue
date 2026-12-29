<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { licenseError, listLicenseSubmissions, reviewLicense, type LicenseSubmission } from '../../../api/license'

const status = ref('PENDING_REVIEW')
const items = ref<LicenseSubmission[]>([])
const loading = ref(false)
const busyId = ref<number>()
const error = ref('')
const notice = ref('')
const statuses = [['PENDING_REVIEW', '待审核'], ['APPROVED', '已通过'], ['REJECTED', '已拒绝'], ['SUPERSEDED', '已重新提交']]

async function load() {
  loading.value = true
  error.value = notice.value = ''
  try { items.value = (await listLicenseSubmissions(status.value)).items }
  catch (e) { error.value = licenseError(e) }
  finally { loading.value = false }
}
async function decide(item: LicenseSubmission, approve: boolean) {
  const reason = approve ? '' : (prompt('请输入拒绝原因')?.trim() ?? '')
  if (!approve && !reason) return
  const depositFree = approve && confirm('通过后是否同时授予该用户“模拟免押资格”？')
  busyId.value = item.id
  error.value = notice.value = ''
  try {
    await reviewLicense(item.id, approve, reason, depositFree)
    notice.value = `申请 ${item.id} 已${approve ? '通过' : '拒绝'}`
    await load()
  } catch (e) { error.value = licenseError(e) }
  finally { busyId.value = undefined }
}
onMounted(load)
</script>

<template>
  <section class="wrap">
    <div class="split title"><h2>驾驶资格审核</h2><button class="soft" @click="load">刷新</button></div>
    <div class="tabs pad">
      <button v-for="[value, label] in statuses" :key="value" :class="{ on: status === value }"
        @click="status = value; load()">{{ label }}</button>
    </div>
    <p class="note">仅总部审核人员可处理。证件为虚构测试样证，号码只展示掩码；门店和普通用户不能查看这里。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>
    <p v-if="loading" class="box empty">正在加载…</p>
    <p v-else-if="!items.length" class="box empty">当前没有{{ statuses.find(s => s[0] === status)?.[1] }}记录。</p>
    <article v-for="item in items" :key="item.id" class="box result">
      <div class="split">
        <div>
          <h3>#{{ item.id }}　{{ item.verifiedName }}　<span class="pill">{{ item.status }}</span></h3>
          <p>{{ item.licenseClass }}　有效期 {{ item.validFrom }} 至 {{ item.validUntil }}</p>
          <p class="sub">证件号 {{ item.idNumberMasked }}　驾驶证号 {{ item.licenseNoMasked }}　提交 {{ new Date(item.createdAt).toLocaleString('zh-CN') }}</p>
          <p v-if="item.rejectReason" class="error">拒绝原因：{{ item.rejectReason }}</p>
        </div>
        <div v-if="item.status === 'PENDING_REVIEW'" class="row">
          <button class="soft" :disabled="busyId === item.id" @click="decide(item, false)">拒绝</button>
          <button class="go" :disabled="busyId === item.id" @click="decide(item, true)">通过</button>
        </div>
      </div>
      <p class="note">审核前请由经办人在受控环境核对证件图片；课程演示只使用虚构样证，不接真实 OCR。</p>
    </article>
  </section>
</template>

<style scoped>
.result { margin-top:14px; } .result h3 { margin:0; } .pill { font-size:13px; padding:3px 9px; border-radius:12px; background:#eef3fa; }
.row { display:flex; gap:10px; align-items:center; } .error { color:#c0392b; } .success { color:#087443; }
</style>
