<template>
  <section class="table-panel" :aria-busy="loading">
    <div v-if="failed" class="state" role="alert">
      审查对比加载失败
      <el-button @click="load">重试</el-button>
    </div>
    <template v-else>
      <el-table v-loading="loading" :data="data?.records ?? []" stripe row-key="id" element-loading-text="正在加载审查对比">
        <el-table-column v-if="!compact" label="项目" min-width="82">
          <template #default="{ row }">
            <span class="project-name">{{ row.projectName }}</span>
            <span class="hint">第 {{ row.roundNo }} 轮</span>
          </template>
        </el-table-column>
        <el-table-column :label="compact ? '提交与审查结果' : '提交信息'" min-width="135">
          <template #default="{ row }">
            <div v-if="compact" class="between">
              <span class="hint">{{ row.projectName }} · 第 {{ row.roundNo }} 轮</span>
              <span :class="['badge', row.status]">{{ statusText[row.status as ShadowStatus] }}</span>
            </div>
            <button type="button" class="target" :title="row.targetTitle || row.headSha || row.targetId" @click="selected = row.id">
              {{ row.targetTitle || row.headSha || row.targetId || '任务 #' + row.originalTaskId }}
            </button>
            <span class="hint">{{ [row.operatorName, row.createdAt].filter(Boolean).join(' · ') }}</span>
            <template v-if="compact">
              <p class="mobile-results">
                <span class="formal">V1 {{ result(row.originalIssueCount, row.originalScore) }}</span>
                <span class="experimental">V2 {{ result(row.shadowIssueCount, row.shadowScore) }}</span>
              </p>
              <span class="hint">{{ distribution(row) }}</span>
              <el-button link class="table-action" :aria-label="'查看对比 ' + row.id" @click="selected = row.id">查看对比</el-button>
            </template>
          </template>
        </el-table-column>
        <template v-if="!compact">
          <el-table-column label="影子状态" width="84">
            <template #default="{ row }">
              <span :class="['badge', row.status]">{{ statusText[row.status as ShadowStatus] }}</span>
            </template>
          </el-table-column>
          <el-table-column label="正式 V1" min-width="66">
            <template #default="{ row }">
              <span class="formal">{{ result(row.originalIssueCount, row.originalScore) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="影子 V2" min-width="66">
            <template #default="{ row }">
              <span class="experimental">{{ result(row.shadowIssueCount, row.shadowScore) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="问题分布" min-width="114">
            <template #default="{ row }">{{ distribution(row) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="92" fixed="right">
            <template #default="{ row }">
              <el-button link class="table-action" :aria-label="'查看对比 ' + row.id" @click="selected = row.id">查看对比</el-button>
            </template>
          </el-table-column>
        </template>
        <template #empty>
          <div v-if="!loading" class="state">
            暂无对比记录
            <span class="hint">请检查筛选条件。灰度项目完成正式审查后，V2 会按比例抽样审查。</span>
          </div>
        </template>
      </el-table>
      <ShadowPagination v-if="data" v-model:page="pageNo" v-model:size="pageSize" :total="data.total" />
    </template>
    <ShadowDetail v-if="selected != null" :id="selected" @close="selected = undefined" />
  </section>
</template>

<script setup lang="ts">
import { ref, watch } from "vue";
import { fetchComparisons, type DateFilter, type ShadowStatus } from "../../api/shadow";
import { useCompactActions } from "../useCompactActions";
import { result, distribution, statusText } from "./display";
import { useShadowResource } from "./useShadowResource";
import ShadowDetail from "./ShadowDetail.vue";
import ShadowPagination from "./ShadowPagination.vue";

const props = defineProps<{ filters: DateFilter & { status?: ShadowStatus; keyword?: string } }>();
const selected = ref<number>();
const compact = useCompactActions();
const pageNo = ref(1);
const pageSize = ref(10);
const { data, failed, loading, load } = useShadowResource(signal =>
  fetchComparisons({ ...props.filters, pageNo: pageNo.value, pageSize: pageSize.value }, signal));

watch(() => props.filters, () => { pageNo.value = 1; });
watch([() => props.filters, pageNo, pageSize], load, { immediate: true });
</script>

<style scoped>
.project-name { overflow-wrap: anywhere; }
.formal, .experimental { display: inline-block; text-wrap: balance; word-break: normal; }
.target {
  display: block;
  max-width: 100%;
  padding: 0;
  border: 0;
  background: none;
  color: inherit;
  cursor: pointer;
  text-align: left;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.target:hover, .target:focus-visible { color: var(--cr-primary-deep); text-decoration: underline; }
@media (max-width: 720px) {
  .target { white-space: normal; overflow-wrap: anywhere; margin: 6px 0 2px; font-weight: 600; }
  .mobile-results { display: flex; gap: 4px 14px; flex-wrap: wrap; margin-top: 6px; font-size: 13px; }
  .table-action { margin-top: 8px; }
  .between .hint { overflow-wrap: anywhere; word-break: break-all; }
}
</style>
