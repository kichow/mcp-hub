<script setup lang="ts">
import type { DatasourceView } from '../../api/types'
import IconMore from '../../components/icons/IconMore.vue'

defineProps<{
  row: DatasourceView
  admin: boolean
  ready: boolean
  testing: boolean
  toggling: boolean
}>()
const emit = defineEmits<{
  test: [row: DatasourceView]
  edit: [row: DatasourceView]
  view: [row: DatasourceView]
  toggle: [row: DatasourceView]
}>()
</script>

<template>
  <div class="row-actions">
    <template v-if="admin">
      <button type="button" class="row-btn" :disabled="testing" :aria-busy="testing"
        :aria-label="`测试 ${row.code} 的连接`" @click="emit('test', row)">
        {{ testing ? '测试中' : '测试' }}
      </button>
      <button type="button" class="row-btn" :disabled="!ready" @click="emit('edit', row)">编辑</button>
      <el-dropdown trigger="click" @command="(command: string) => command === 'toggle' && emit('toggle', row)">
        <button type="button" class="row-btn is-more" aria-label="更多操作"
          :disabled="toggling" :aria-busy="toggling"><IconMore /></button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="toggle" :class="{ 'hub-menu-danger': row.enabled }">
              {{ row.enabled ? '停用' : '启用' }}
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </template>
    <button v-else type="button" class="row-btn" :disabled="!ready" @click="emit('view', row)">查看</button>
  </div>
</template>
