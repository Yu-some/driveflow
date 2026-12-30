<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import {
  getDriverLicense, licenseError, submitDriverLicense, uploadLicenseDocument,
  type DriverLicense,
} from '../api/license'
import { today } from '../api/vehicle'

const license = ref<DriverLicense>()
const busy = ref(false)
const error = ref('')
const success = ref('')
const props = defineProps<{ allowUpdate?: boolean }>()
const frontName = ref('')
const backName = ref('')
let frontFile: File | undefined
let backFile: File | undefined
const form = reactive({ verifiedName: '', idNumber: '', licenseNo: '', licenseClass: 'C1', validFrom: '', validUntil: '' })
const licenseMessage = computed(() => {
  if (!license.value?.license) return ''
  if (!license.value.eligibleNow) {
    return license.value.license.validUntil < today()
      ? '驾驶证已过期，请重新提交。'
      : '驾驶证尚未生效，生效日期需不晚于取车日。'
  }
  return ''
})

async function load() {
  error.value = ''
  try { license.value = await getDriverLicense() }
  catch (e) { error.value = licenseError(e) }
}
function pickFront(event: Event) {
  frontFile = (event.target as HTMLInputElement).files?.[0]
  frontName.value = frontFile?.name ?? ''
}
function pickBack(event: Event) {
  backFile = (event.target as HTMLInputElement).files?.[0]
  backName.value = backFile?.name ?? ''
}
async function submit() {
  error.value = success.value = ''
  if (!frontFile || !backFile) { error.value = '请选择驾驶人证件的正面和副本两张图片。'; return }
  if (!form.verifiedName.trim() || !form.idNumber.trim() || !form.licenseNo.trim()) {
    error.value = '请填写证件姓名、证件号和驾驶证号。'; return
  }
  if (!form.validFrom || !form.validUntil || form.validFrom > form.validUntil) {
    error.value = '请检查驾驶证有效期。'; return
  }
  busy.value = true
  try {
    const front = await uploadLicenseDocument(frontFile)
    const back = await uploadLicenseDocument(backFile)
    await submitDriverLicense({ ...form, frontFileId: front.id, backFileId: back.id })
    success.value = '模拟证件已提交，等待总部审核。'
    frontFile = backFile = undefined
    frontName.value = backName.value = ''
    await load()
  } catch (e) { error.value = licenseError(e) }
  finally { busy.value = false }
}
onMounted(load)
</script>

<template>
  <section class="box license-box">
    <div class="split">
      <h3>驾驶资格认证</h3>
      <span class="pill" :class="{ ok: license?.status === 'VERIFIED', bad: license?.status === 'REJECTED' || license?.status === 'EXPIRED' }">
        {{ license?.status === 'MISSING' ? '未提交' : license?.status === 'PENDING_REVIEW' ? '审核中'
          : license?.status === 'VERIFIED' ? '已认证' : license?.status === 'REJECTED' ? '已拒绝' : license?.status === 'EXPIRED' ? '已过期' : '加载中' }}
      </span>
    </div>
    <p class="note">课程演示仅接受虚构“测试样证”图片和虚构号码，不接交管、OCR 或真实身份认证。请勿上传真实证件。</p>
    <template v-if="license?.license">
      <p><b>{{ license.license.verifiedName }}</b>　{{ license.license.licenseClass }}　有效期 {{ license.license.validFrom }} 至 {{ license.license.validUntil }}</p>
      <p class="sub">证件号 {{ license.license.idNumberMasked }}　驾驶证号 {{ license.license.licenseNoMasked }}
        <span v-if="license.depositFreeEligible">　<span class="pill active">模拟免押资格</span></span></p>
      <p v-if="licenseMessage" class="error">{{ licenseMessage }}</p>
    </template>
    <p v-if="license?.status === 'PENDING_REVIEW'" class="sub" role="status">认证资料已提交，等待总部审核。</p>
    <p v-if="license?.latestSubmission?.status === 'REJECTED'" class="error">
      审核未通过：{{ license.latestSubmission.rejectReason }}
    </p>
    <form v-if="license && license.status !== 'PENDING_REVIEW' && license.latestSubmission?.status !== 'PENDING_REVIEW' && (props.allowUpdate || !license?.eligibleNow)" class="license-form" @submit.prevent="submit">
      <div class="grid">
        <label>证件姓名<input v-model="form.verifiedName" maxlength="40" required placeholder="示例：测试驾驶员甲"></label>
        <label>虚构证件号<input v-model="form.idNumber" maxlength="32" required placeholder="TEST-ID-000001"></label>
        <label>虚构驾驶证号<input v-model="form.licenseNo" maxlength="32" required placeholder="TEST-DL-000001"></label>
        <label>准驾车型<select v-model="form.licenseClass"><option>C1</option><option>C2</option></select>
          <span class="sub">C2 可租自动挡；手动挡需 C1。</span></label>
        <label>有效期起<input v-model="form.validFrom" type="date" required></label>
        <label>有效期至<input v-model="form.validUntil" type="date" :min="form.validFrom" required></label>
      </div>
      <div class="row">
        <label>证件正面图片<input type="file" accept="image/png,image/jpeg" required @change="pickFront"><span class="sub">{{ frontName || '请选择测试样证正面' }}</span></label>
        <label>证件副本图片<input type="file" accept="image/png,image/jpeg" required @change="pickBack"><span class="sub">{{ backName || '请选择测试样证副本' }}</span></label>
      </div>
      <button class="go" :disabled="busy">{{ busy ? '正在提交…' : '提交模拟审核' }}</button>
    </form>
    <button v-if="(!license && error) || license?.status === 'PENDING_REVIEW'" type="button" class="soft" @click="load">刷新认证状态</button>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="success" class="success" role="status">{{ success }}</p>
  </section>
</template>

<style scoped>
.license-box { margin-top:22px; grid-column:1/-1; }
.license-box .pill { background:#eef3fa; color:#435573; }
.license-box .pill.ok,.license-box .pill.active { background:#e5f8ef; color:#0b7949; }
.license-box .pill.bad { background:#fff0ee; color:#b93c2a; }
.license-form { margin-top:16px; border-top:1px solid var(--line); padding-top:16px; }
.license-form .row { display:flex; flex-wrap:wrap; gap:16px; margin:16px 0; }
.license-form label { display:flex; flex-direction:column; gap:6px; font-weight:600; }
.license-form input,.license-form select { padding:8px; border:1px solid var(--line); border-radius:8px; }
.license-box .error { color:#c0392b; } .license-box .success { color:#087443; }
</style>
