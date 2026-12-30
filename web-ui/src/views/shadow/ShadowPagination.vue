<template>
  <div class="pagination-bar">
    <span>共 {{ number(total) }} 条</span>
    <div class="pagination-actions">
      <el-pagination v-model:current-page="page" :page-size="size" :total="total" layout="prev, pager, next"
                     :pager-count="compact ? 5 : 7" :size="compact ? 'small' : 'default'" background />
      <el-select v-model="size" class="page-size-select" aria-label="每页条数" @change="page = 1">
        <el-option v-for="count in [10, 20, 50]" :key="count" :label="count + '条/页'" :value="count" />
      </el-select>
    </div>
  </div>
</template>

<script setup lang="ts">
import { useCompactActions } from "../useCompactActions";
import { number } from "./display";

defineProps<{ total: number }>();
const page = defineModel<number>("page", { required: true });
const size = defineModel<number>("size", { required: true });
const compact = useCompactActions();
</script>

<style scoped>
.pagination-bar, .pagination-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
.pagination-bar { margin-top: 18px; justify-content: space-between; color: var(--cr-text-soft); font-size: 13px; }
.pagination-actions { min-width: 0; }
.page-size-select { width: 116px; }
@media (max-width: 720px) {
  .pagination-actions { display: contents; }
  .pagination-bar :deep(.el-pagination) { order: 1; width: 100%; justify-content: center; }
  .pagination-bar :deep(.el-pagination.is-background .number) { margin-inline: 2px; }
}
</style>
