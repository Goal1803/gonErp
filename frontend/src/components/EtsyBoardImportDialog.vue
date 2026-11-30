<template>
  <q-dialog :model-value="modelValue" persistent @update:model-value="v => emit('update:modelValue', v)">
    <q-card class="bg-dark text-white" :style="result ? 'width:1100px;max-width:95vw' : 'width:520px;max-width:95vw'">
      <q-card-section class="row items-center no-wrap" style="background: rgba(0,188,212,0.12)">
        <q-icon name="file_upload" size="sm" color="cyan-4" class="q-mr-sm" />
        <div class="text-h6">{{ result ? 'Etsy import report' : 'Import Etsy orders' }}</div>
        <q-space />
        <q-btn flat round dense icon="close" color="grey-5" :disable="importing" @click="close" />
      </q-card-section>

      <!-- Step 1: pick files -->
      <q-card-section v-if="!result" class="q-gutter-md">
        <q-file v-model="ordersFile" label="Etsy Sold Orders (EtsySoldOrders….csv) *" dense outlined dark
          accept=".csv,.xlsx" clearable>
          <template #prepend><q-icon name="receipt_long" /></template>
        </q-file>
        <q-file v-model="itemsFile" label="Etsy Sold Order Items (EtsySoldOrderItems….csv) *" dense outlined dark
          accept=".csv,.xlsx" clearable>
          <template #prepend><q-icon name="list_alt" /></template>
        </q-file>
        <div class="text-caption text-cyan-4 q-pa-sm"
          style="background: rgba(0,188,212,0.08); border-radius: 6px; border: 1px solid rgba(0,188,212,0.15)">
          One card per order is created in the <b>Draft</b> column (name = order ID, description = item options,
          personalization and customer address), tagged with the <b>CSV Imported</b> label. Orders whose ID already appears in a card name on any
          POD Order board (archived cards included) are skipped.
        </div>
        <div class="text-caption text-grey-5">
          Use the original CSV files downloaded from Etsy. Excel (.xlsx) also works, but Excel may have changed
          some values (e.g. leading zeros of ZIP codes).
        </div>
      </q-card-section>

      <!-- Step 2: report -->
      <template v-else>
        <q-card-section class="row q-gutter-sm items-center">
          <q-badge color="grey-8" class="q-pa-sm text-body2">{{ result.totalOrders }} orders in file</q-badge>
          <q-badge color="green-7" class="q-pa-sm text-body2">{{ result.createdCount }} created</q-badge>
          <q-badge color="orange-8" class="q-pa-sm text-body2">{{ result.skippedCount }} skipped</q-badge>
          <q-badge v-if="result.errorCount" color="red-7" class="q-pa-sm text-body2">{{ result.errorCount }} errors</q-badge>
          <q-space />
          <q-btn unelevated color="green-8" icon="download" no-caps label="Download skipped (Excel)"
            :disable="!result.skipped.length" :loading="exporting" @click="downloadSkipped" />
        </q-card-section>

        <q-tabs v-model="tab" dense align="left" active-color="cyan-4" indicator-color="cyan-4" class="text-grey-5 q-px-md">
          <q-tab name="skipped" no-caps :label="`Skipped (${result.skipped.length})`" />
          <q-tab name="created" no-caps :label="`Created (${result.created.length})`" />
        </q-tabs>
        <q-separator dark />

        <q-card-section class="q-pt-sm">
          <div v-if="tab === 'skipped'" class="row q-gutter-sm q-mb-sm">
            <q-select v-model="reasonFilter" :options="reasonOptions" emit-value map-options dense outlined dark
              options-dark style="min-width:240px" label="Reason" />
            <q-input v-model="search" dense outlined dark clearable placeholder="Search order / customer / SKU"
              style="min-width:260px">
              <template #prepend><q-icon name="search" /></template>
            </q-input>
          </div>
          <q-input v-else v-model="search" dense outlined dark clearable placeholder="Search order / customer / SKU"
            class="q-mb-sm" style="max-width:300px">
            <template #prepend><q-icon name="search" /></template>
          </q-input>

          <q-table v-if="tab === 'skipped'" dark flat dense :rows="filteredSkipped" :columns="skippedColumns"
            row-key="orderId" :pagination="{ rowsPerPage: 50 }" :rows-per-page-options="[25, 50, 100, 0]"
            class="bg-transparent">
            <template #body-cell-reason="props">
              <q-td :props="props" style="white-space:normal;min-width:320px">
                <q-badge :color="reasonColor(props.row.reasonCode)" class="q-mr-xs">{{ reasonLabel(props.row.reasonCode) }}</q-badge>
                <span class="text-grey-4">{{ props.row.reason }}</span>
              </q-td>
            </template>
          </q-table>

          <q-table v-else dark flat dense :rows="filteredCreated" :columns="createdColumns"
            row-key="orderId" :pagination="{ rowsPerPage: 50 }" :rows-per-page-options="[25, 50, 100, 0]"
            class="bg-transparent" />
        </q-card-section>
      </template>

      <q-card-actions align="right">
        <template v-if="!result">
          <q-btn flat label="Cancel" color="grey-5" no-caps :disable="importing" @click="close" />
          <q-btn unelevated label="Import" color="cyan-7" no-caps :loading="importing"
            :disable="!ordersFile || !itemsFile" @click="doImport" />
        </template>
        <template v-else>
          <q-btn flat label="Import more" color="cyan-5" no-caps @click="reset" />
          <q-btn flat label="Close" color="grey-5" no-caps @click="close" />
        </template>
      </q-card-actions>
    </q-card>
  </q-dialog>
</template>

<script setup>
import { ref, computed } from 'vue'
import { useQuasar } from 'quasar'
import { etsyBoardImportApi } from 'src/api/tasks'
import { saveBlob } from 'src/utils/fileUrl'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  boardId: { type: [Number, String], required: true }
})
const emit = defineEmits(['update:modelValue', 'imported'])
const $q = useQuasar()

const ordersFile = ref(null)
const itemsFile = ref(null)
const importing = ref(false)
const exporting = ref(false)
const result = ref(null)
const tab = ref('skipped')
const reasonFilter = ref('ALL')
const search = ref('')

const REASONS = {
  ALREADY_EXISTS: { label: 'Already exists', color: 'orange-8' },
  MISSING_IN_ORDERS_FILE: { label: 'Not in Orders file', color: 'purple-6' },
  MISSING_IN_ITEMS_FILE: { label: 'Not in Items file', color: 'purple-6' },
  ERROR: { label: 'Error', color: 'red-7' }
}
const reasonLabel = (code) => REASONS[code]?.label || code
const reasonColor = (code) => REASONS[code]?.color || 'grey-7'

const reasonOptions = computed(() => {
  const counts = {}
  for (const s of result.value?.skipped || []) counts[s.reasonCode] = (counts[s.reasonCode] || 0) + 1
  return [
    { label: `All (${result.value?.skipped.length || 0})`, value: 'ALL' },
    ...Object.keys(counts).map(code => ({ label: `${reasonLabel(code)} (${counts[code]})`, value: code }))
  ]
})

const matchesSearch = (row) => {
  const q = (search.value || '').trim().toLowerCase()
  if (!q) return true
  return [row.orderId, row.customerName, row.sku].some(v => (v || '').toLowerCase().includes(q))
}
const filteredSkipped = computed(() => (result.value?.skipped || [])
  .filter(r => reasonFilter.value === 'ALL' || r.reasonCode === reasonFilter.value)
  .filter(matchesSearch))
const filteredCreated = computed(() => (result.value?.created || []).filter(matchesSearch))

const skippedColumns = [
  { name: 'orderId', label: 'Order ID', field: 'orderId', align: 'left', sortable: true },
  { name: 'saleDate', label: 'Sale date', field: 'saleDate', align: 'left', sortable: true },
  { name: 'customerName', label: 'Customer', field: 'customerName', align: 'left', sortable: true },
  { name: 'sku', label: 'SKU', field: 'sku', align: 'left' },
  { name: 'reason', label: 'Reason', field: 'reason', align: 'left' }
]
const createdColumns = [
  { name: 'orderId', label: 'Order ID / Card', field: 'orderId', align: 'left', sortable: true },
  { name: 'saleDate', label: 'Sale date', field: 'saleDate', align: 'left', sortable: true },
  { name: 'customerName', label: 'Customer', field: 'customerName', align: 'left', sortable: true },
  { name: 'sku', label: 'SKU', field: 'sku', align: 'left' },
  { name: 'itemCount', label: 'Items', field: 'itemCount', align: 'right', sortable: true }
]

async function doImport () {
  if (!ordersFile.value || !itemsFile.value) return
  importing.value = true
  try {
    const res = await etsyBoardImportApi.importEtsy(props.boardId, ordersFile.value, itemsFile.value)
    result.value = res.data.data
    tab.value = result.value.skipped.length ? 'skipped' : 'created'
    reasonFilter.value = 'ALL'
    search.value = ''
    $q.notify({
      type: 'positive',
      message: `Etsy import: ${result.value.createdCount} card(s) created, ${result.value.skippedCount} skipped` +
        (result.value.errorCount ? `, ${result.value.errorCount} error(s)` : '')
    })
    emit('imported', result.value)
  } catch (err) {
    $q.notify({ type: 'negative', message: err.response?.data?.message || 'Import failed', timeout: 6000 })
  } finally {
    importing.value = false
  }
}

async function downloadSkipped () {
  exporting.value = true
  try {
    const res = await etsyBoardImportApi.exportSkipped(props.boardId, result.value.skipped)
    const stamp = new Date().toISOString().slice(0, 16).replace(/[-:T]/g, '')
    saveBlob(res.data, `etsy-import-skipped-${stamp}.xlsx`)
  } catch {
    $q.notify({ type: 'negative', message: 'Failed to build the Excel file' })
  } finally {
    exporting.value = false
  }
}

function reset () {
  ordersFile.value = null
  itemsFile.value = null
  result.value = null
}

function close () {
  if (importing.value) return
  reset()
  emit('update:modelValue', false)
}
</script>
