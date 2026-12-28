<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import {
  loadAuthorizedPreview, publicFileUrl, uploadError, uploadImage,
  type FileScope,
} from '../../../api/file'
import DriveIcon from '../../../components/DriveIcon.vue'

const MAX = 5 * 1024 * 1024
const scope = ref<FileScope>('VEHICLE')
const selectedFile = ref<File>()
const fileInput = ref<HTMLInputElement>()
const busy = ref(false)
const error = ref('')
const success = ref('')
const previewError = ref('')
const preview = ref('')
const uploaded = ref<{ id: string; scope: FileScope; name: string; size: number }>()
let objectUrl = ''

const scopeHint = computed(() => scope.value === 'VEHICLE'
  ? '公开车辆图：匿名访客也能按文件编号读取，适合上架车辆展示。请勿上传含个人信息的照片。'
  : '交接凭证：仅管理员和交接单所属订单的用户可读，其他普通用户访问会得到“资源不存在”。')

function clearPreview() {
  if (objectUrl) URL.revokeObjectURL(objectUrl)
  objectUrl = ''
  preview.value = ''
}
function resetResult() {
  clearPreview()
  uploaded.value = undefined
  previewError.value = ''
  error.value = success.value = ''
}
function clearSelected() {
  selectedFile.value = undefined
  if (fileInput.value) fileInput.value.value = ''
}
function changeScope() {
  clearSelected()
  resetResult()
}
function choose(event: Event) {
  resetResult()
  const value = (event.target as HTMLInputElement).files?.[0]
  selectedFile.value = value
  if (!value) return
  if (value.type && !['image/png', 'image/jpeg'].includes(value.type)) {
    error.value = '仅支持 PNG 或 JPEG 图片。'
    clearSelected()
    return
  }
  if (value.size < 1 || value.size > MAX) {
    error.value = value.size < 1 ? '不能上传空文件。' : '图片不能超过 5 MiB。'
    clearSelected()
  }
}
function formatSize(bytes: number) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / 1024 / 1024).toFixed(2) + ' MiB'
}
async function submit() {
  const chosen = selectedFile.value
  if (!chosen) {
    error.value = '请先选择一张 PNG 或 JPEG 图片。'
    return
  }
  if (busy.value) return
  busy.value = true
  error.value = success.value = ''
  try {
    const result = await uploadImage(chosen, scope.value)
    uploaded.value = { id: result.id, scope: scope.value, name: chosen.name, size: chosen.size }
    success.value = '上传成功，文件已保存为受控随机名称。'
    if (scope.value === 'VEHICLE') {
      preview.value = publicFileUrl(result.id)
    } else {
      try {
        objectUrl = await loadAuthorizedPreview(result.id)
        preview.value = objectUrl
      } catch {
        previewError.value = '上传已成功，但管理员预览暂时无法加载；可稍后刷新重试。'
      }
    }
    clearSelected()
  } catch (e) {
    error.value = uploadError(e)
  } finally {
    busy.value = false
  }
}
onUnmounted(clearPreview)
</script>

<template>
  <div class="wrap">
    <div class="split title">
      <div>
        <h2>图片上传</h2>
        <p class="sub">管理员上传车辆图片或交接凭证。客户端先检查大小，服务端再按文件头确认真实类型并记录脱敏审计。</p>
      </div>
      <button class="soft" @click="changeScope">清空当前内容</button>
    </div>
    <div class="upload-grid">
      <form class="box upload-form" @submit.prevent="submit">
        <h3><DriveIcon name="layers" />选择图片用途</h3>
        <label for="upload-scope">可见范围</label>
        <select id="upload-scope" v-model="scope" :disabled="busy" @change="changeScope">
          <option value="VEHICLE">公开车辆图（VEHICLE）</option>
          <option value="HANDOVER">交接私有凭证（HANDOVER）</option>
        </select>
        <p class="note">{{ scopeHint }}</p>
        <label for="upload-file">图片文件</label>
        <input id="upload-file" ref="fileInput" type="file" accept="image/png,image/jpeg"
               :disabled="busy" aria-describedby="upload-rules" @change="choose" />
        <p v-if="selectedFile" class="chosen">已选择：{{ selectedFile.name }}（{{ formatSize(selectedFile.size) }}）</p>
        <p id="upload-rules" class="sub">仅 JPEG / PNG，大小 1 字节至 5 MiB（含边界）。伪装后缀、空文件和超限文件会被服务端拒绝。</p>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-else-if="success" class="success" role="status">{{ success }}</p>
        <div class="actions">
          <button class="go" type="submit" :disabled="busy">{{ busy ? '正在上传…' : '上传图片' }}</button>
          <button class="soft" type="button" :disabled="busy" @click="clearSelected">重新选择</button>
        </div>
      </form>

      <section class="box result" aria-live="polite">
        <h3><DriveIcon name="shield" />上传结果与反馈</h3>
        <template v-if="uploaded">
          <div v-if="preview" class="preview"><img :src="preview" :alt="'已上传图片 ' + uploaded.id"></div>
          <p v-else class="empty preview-empty">预览不可用，但仍可凭文件编号按权限读取。</p>
          <p v-if="previewError" class="error">{{ previewError }}</p>
          <dl>
            <div><dt>文件编号</dt><dd><strong>{{ uploaded.id }}</strong></dd></div>
            <div><dt>用途</dt><dd>{{ uploaded.scope === 'VEHICLE' ? '公开车辆图' : '交接私有凭证' }}</dd></div>
            <div><dt>原始文件名</dt><dd>{{ uploaded.name }}</dd></div>
            <div><dt>大小</dt><dd>{{ formatSize(uploaded.size) }}</dd></div>
            <div><dt>读取地址</dt><dd class="url">{{ publicFileUrl(uploaded.id) }}</dd></div>
          </dl>
          <p class="note" v-if="uploaded.scope === 'VEHICLE'">
            公开车图可匿名读取，数据库仅保存随机存储名，不保存本机绝对路径或原始文件名。
          </p>
          <p class="note" v-else>
            该凭证尚未关联交接单；普通用户即使知道编号也无法读取，需经订单交接关系反查为所属用户后才可见。
          </p>
        </template>
        <p v-else class="empty">选择图片并上传后，这里会显示文件编号、读取地址和预览。</p>
      </section>
    </div>
  </div>
</template>

<style scoped>
.upload-grid { display:grid; grid-template-columns:minmax(0,1.08fr) minmax(300px,.92fr); gap:22px; align-items:start; }
.upload-form h3, .result h3 { display:flex; align-items:center; gap:8px; }
.upload-form label { margin-top:16px; font-weight:700; color:#1b2b42; }
.upload-form label+select, .upload-form label+input { margin-top:7px; }
.upload-form input[type=file] { padding:8px; background:#f8fbff; }
.upload-form .note { margin-top:12px; }
.chosen { margin-top:9px; color:#075ed5; font-weight:600; overflow-wrap:anywhere; }
.actions { display:flex; gap:10px; flex-wrap:wrap; margin-top:8px; }
.error, .success { margin-top:12px; font-size:14px; }
.success { color:#087443; font-weight:600; }
.preview { display:grid; place-items:center; background:#f2f7ff; border:1px solid var(--line); border-radius:12px; padding:10px; }
.preview img { max-width:100%; max-height:270px; width:auto; height:auto; display:block; border-radius:8px; }
.preview-empty { padding:30px 10px; }
.result dl { margin:0; display:grid; gap:9px; }
.result dl div { display:grid; grid-template-columns:96px minmax(0,1fr); gap:10px; align-items:start; }
.result dt { color:var(--muted); font-size:13px; }
.result dd { margin:0; overflow-wrap:anywhere; }
.url { font-family:Consolas,monospace; font-size:13px; color:#075ed5; }
@media(max-width:860px) { .upload-grid { grid-template-columns:1fr; } }
</style>
