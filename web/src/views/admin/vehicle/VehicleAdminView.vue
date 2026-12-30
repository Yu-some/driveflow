<script setup lang="ts">
import { useStores } from '../../../api/stores'
import { useSession } from '../../../stores/session'
const { stores, name } = useStores()
const branch = useSession().user?.storeId
import { computed, onMounted, ref } from 'vue'
import {
  adminFleet, createVehicle, patchVehicle, statuses, vehicleError, energies, gearboxes, energyLabel, gearboxLabel,
  type AdminVehicle, type VehicleInput,
} from '../../../api/vehicle'
import { publicFileUrl, uploadError, uploadImage } from '../../../api/file'

const filters: [string, string][] = [['', '全部'], ...statuses.map(([value, label]) => [value, label] as [string, string])]
const rows = ref<AdminVehicle[]>([])
const total = ref(0)
const page = ref(1)
const filter = ref('')
const error = ref('')
const notice = ref('')
const busy = ref(false)
const uploading = ref(false)
const editing = ref<AdminVehicle>()
const form = ref<VehicleInput>(blank())
const picker = ref<HTMLInputElement>()
const dialog = ref<HTMLDialogElement>()

function blank(): VehicleInput {
  return { storeId: branch || 1, plateNo: '', brand: '', model: '', category: '经济型', seats: 5,
    dailyPrice: '300.00', status: 'DRAFT', energy: 'PETROL', gearbox: 'AUTO', luggageL: 500, imageIds: [] }
}
const title = computed(() => editing.value ? '编辑车辆 · ' + editing.value.plateNo : '新增车辆')

async function load(index = page.value) {
  busy.value = true
  error.value = ''
  try {
    const data = await adminFleet(filter.value, index)
    rows.value = data.items
    total.value = data.total
    page.value = index
  } catch (e) { error.value = vehicleError(e) }
  finally { busy.value = false }
}
onMounted(() => load(1))

const statusLabels: Record<string, string> = {
  DRAFT: '草稿', LISTED: '已上架', MAINTENANCE: '维保中', OFFLINE: '已下架',
  TRANSFER: '调拨中', PENDING_INBOUND: '待入库',
}
function statusLabel(status: string) {
  return statusLabels[status] || status
}

function open(car?: AdminVehicle) {
  if (car?.status === 'TRANSFER' || car?.status === 'PENDING_INBOUND') {
    error.value = '调拨或待入库中的车辆暂不能编辑，请先完成调拨/入库。'
    return
  }
  editing.value = car
  notice.value = ''
  form.value = car
    ? { plateNo: car.plateNo, brand: car.brand, model: car.model, category: car.category, seats: car.seats,
        dailyPrice: car.dailyPrice, status: car.status, energy: car.energy, gearbox: car.gearbox,
        luggageL: car.luggageL, imageIds: [...car.imageIds] }
    : blank()
  error.value = ''
  dialog.value?.showModal()
}

async function upload(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || uploading.value) return
  uploading.value = true
  error.value = ''
  try {
    const saved = await uploadImage(file, 'VEHICLE')
    form.value.imageIds.push(saved.id)
  } catch (e) { error.value = uploadError(e) }
  finally { uploading.value = false }
}

function move(index: number, step: number) {
  const ids = form.value.imageIds
  const target = index + step
  if (target < 0 || target >= ids.length) return
  const swapped = ids[target]
  ids[target] = ids[index]
  ids[index] = swapped
}

function removeImage(index: number) {
  form.value.imageIds.splice(index, 1)
}

async function save() {
  if (busy.value || uploading.value) return
  busy.value = true
  error.value = ''
  try {
    const saved = editing.value
      ? await patchVehicle(editing.value.id, form.value)
      : await createVehicle(form.value)
    notice.value = '已保存 ' + saved.plateNo + '，运营状态为' + statusLabel(saved.status) + '。'
    dialog.value?.close()
    await load()
  } catch (e) { error.value = vehicleError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <section class="wrap">
    <div class="split title">
      <h2>车辆管理</h2>
      <div class="row">
        <button class="soft" :disabled="busy" @click="load()">刷新</button>
        <button class="go" @click="open()">新增车辆</button>
      </div>
    </div>
    <div class="tabs">
      <button v-for="[value, label] in filters" :key="value" :class="{ on: filter === value }"
        @click="filter = value; load(1)">{{ label }}</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="note">{{ notice }}</p>
    <div class="box scroll">
      <p v-if="busy && !rows.length">正在加载车辆…</p>
      <p v-else-if="!rows.length" class="empty">没有符合条件的车辆。</p>
      <table v-else>
        <thead>
          <tr><th>封面</th><th>车牌</th><th>所属 / 当前门店</th><th>品牌</th><th>车型</th><th>车身</th><th>配置</th><th>座位</th><th>日租</th>
            <th>状态</th><th>车图</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="car in rows" :key="car.id">
            <td>
              <img v-if="car.imageIds.length" class="thumb" :src="publicFileUrl(car.imageIds[0])" :alt="car.model">
              <span v-else class="sub">无</span>
            </td>
            <td>{{ car.plateNo }}</td><td>{{ name(car.homeStoreId) }} / {{ name(car.currentStoreId) }}</td>
            <td>{{ car.brand }}</td>
            <td>{{ car.model }}</td>
            <td>{{ car.category }}</td>
            <td>{{ energyLabel(car.energy) }} · {{ gearboxLabel(car.gearbox) }} · {{ car.luggageL }} L</td>
            <td>{{ car.seats }}</td>
            <td>¥{{ Number(car.dailyPrice).toFixed(2) }}</td>
            <td><span class="tag">{{ statusLabel(car.status) }}</span></td>
            <td>{{ car.imageIds.length }}</td>
            <td><button class="soft" @click="open(car)">编辑</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="total > 10" class="split pad">
      <button :disabled="page === 1" @click="load(page - 1)">上一页</button>
      <span>第 {{ page }} 页 · 共 {{ total }} 辆</span>
      <button :disabled="page * 10 >= total" @click="load(page + 1)">下一页</button>
    </div>

    <dialog ref="dialog">
      <form @submit.prevent="save">
        <h3>{{ title }}</h3>
        <div class="cols">
          <label v-if="!editing">所属门店<select v-model="form.storeId" :disabled="!!branch">
            <option v-for="s in stores" :key="s.id" :value="s.id">{{ s.name }}</option>
          </select></label>
          <label>车牌号<input v-model="form.plateNo" required maxlength="16" placeholder="如 津A12345"></label>
          <label>品牌<input v-model="form.brand" required maxlength="50"></label>
          <label>车型<input v-model="form.model" required maxlength="60"></label>
          <label>车身类型<input v-model="form.category" required maxlength="24" placeholder="如 SUV"></label>
          <label>座位数<input v-model.number="form.seats" type="number" min="1" max="9" required></label>
          <label>能源类型<select v-model="form.energy">
            <option v-for="[code, label] in energies" :key="code" :value="code">{{ label }}</option>
          </select></label>
          <label>挡位<select v-model="form.gearbox">
            <option v-for="[code, label] in gearboxes" :key="code" :value="code">{{ label }}</option>
          </select></label>
          <label>行李空间（升）<input v-model.number="form.luggageL" type="number" min="0" max="2000" required></label>
          <label>基础日租（元）<input v-model="form.dailyPrice" required
            pattern="[0-9]+\.[0-9]{2}" placeholder="300.00"></label>
          <label>运营状态
            <select v-model="form.status">
              <option v-for="[value, label] in statuses" :key="value" :value="value">{{ label }}</option>
            </select>
          </label>
        </div>
        <div>
          <label>车图（顺序即展示顺序，第一张为封面）</label>
          <input ref="picker" type="file" accept="image/png,image/jpeg" hidden @change="upload">
          <button type="button" class="soft" :disabled="uploading" @click="picker?.click()">
            {{ uploading ? '上传中…' : '上传车图' }}
          </button>
          <p v-if="!form.imageIds.length" class="sub">暂未上传车图。</p>
          <div v-else class="shots">
            <figure v-for="(id, index) in form.imageIds" :key="id">
              <img :src="publicFileUrl(id)" :alt="'车图 ' + (index + 1)">
              <figcaption>
                <span>{{ index === 0 ? '封面' : '第 ' + (index + 1) + ' 张' }}</span>
                <button type="button" :disabled="index === 0" @click="move(index, -1)">上移</button>
                <button type="button" :disabled="index === form.imageIds.length - 1" @click="move(index, 1)">下移</button>
                <button type="button" class="danger" @click="removeImage(index)">移除</button>
              </figcaption>
            </figure>
          </div>
          <p class="note">图片上传与读取走 M01 的文件接口，仅支持 PNG 与 JPEG，单张不超过 5 MiB。</p>
        </div>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <div class="split">
          <button type="button" class="soft" @click="dialog?.close()">取消</button>
          <button class="go" :disabled="busy || uploading">保存</button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.thumb { width: 56px; height: 40px; object-fit: cover; border-radius: 6px; display: block; }
.shots { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; margin-top: 10px; }
.shots figure { margin: 0; }
.shots img { width: 100%; aspect-ratio: 4 / 3; object-fit: cover; border-radius: 10px; display: block; }
.shots figcaption { display: flex; flex-wrap: wrap; align-items: center; gap: 4px; font-size: 12px; margin-top: 4px; }
.shots figcaption span { flex: 1 0 100%; color: #45556f; }
.shots figcaption button { padding: 3px 6px; font-size: 12px; }
</style>
