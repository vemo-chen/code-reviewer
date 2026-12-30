<template>
  <section class="paper" :aria-busy="loading">
    <div class="between">
      <h2>审查对比</h2>
      <span v-if="data" class="hint">共 {{ number(data.total) }} 条</span>
    </div>
    <div v-if="loading" class="state" role="status">正在加载审查对比…</div>
    <div v-else-if="failed" class="state" role="alert">
      审查对比加载失败
      <el-button @click="load">重试</el-button>
    </div>
    <div v-else-if="!data?.records.length" class="state">
      <strong>暂无对比记录</strong>
      <span class="hint">请检查筛选条件，或等待灰度项目的正式审查完成。</span>
    </div>
    <div v-else class="rows">
      <div class="row head" aria-hidden="true">
        <span>提交与项目</span><span>影子状态</span><span>正式 V1</span><span>影子 V2</span><span>问题分布</span>
      </div>
      <article v-for="row in data.records" :key="row.id" class="row comparison">
        <div class="target">
          <button type="button" class="shadow-action" @click="selected = row.id">
            {{ row.targetTitle || row.headSha || row.targetId || '任务 #' + row.originalTaskId }}
          </button>
          <p class="hint">{{ row.projectName }} · 第 {{ row.roundNo }} 轮</p>
          <p class="hint">{{ [row.operatorName, row.createdAt].filter(Boolean).join(' · ') }}</p>
        </div>
        <div class="result"><span :class="['badge', row.status]">{{ statusText[row.status] }}</span></div>
        <div>
          <span class="mobile-label">正式 V1</span>
          <b class="formal">{{ number(row.originalIssueCount) }} 项</b>
          <p class="hint">{{ number(row.originalScore) }} 分</p>
        </div>
        <div>
          <span class="mobile-label">影子 V2</span>
          <b class="experimental">{{ row.shadowIssueCount == null ? '—' : number(row.shadowIssueCount) + ' 项' }}</b>
          <p v-if="row.shadowScore != null" class="hint">{{ number(row.shadowScore) }} 分</p>
        </div>
        <div class="distribution">
          <template v-if="row.status === 'SUCCESS' && !row.errorMessage">
            共同 {{ number(row.commonCount) }}
            <p class="hint">仅 V1 {{ number(row.originalOnlyCount) }} · 仅 V2 {{ number(row.shadowOnlyCount) }}</p>
            <p v-if="row.pendingCount" class="hint">待确认 {{ row.pendingCount }}</p>
          </template>
          <span v-else class="hint">{{ row.errorMessage || '暂无对比' }}</span>
        </div>
        <button type="button" class="shadow-action open" :aria-label="'查看对比 ' + row.id" @click="selected = row.id">
          查看对比
        </button>
      </article>
    </div>
    <el-pagination v-if="data && data.total > pageSize" v-model:current-page="pageNo" class="pagination"
                   layout="prev, pager, next" :pager-count="5" :total="data.total" :page-size="pageSize" size="small" />
    <ShadowDetail v-if="selected != null" :id="selected" @close="selected = undefined" />
  </section>
</template>

<script setup lang="ts">
import { ref, watch } from "vue";
import { fetchComparisons, type DateFilter, type ShadowStatus } from "../../api/shadow";
import { number, statusText } from "./display";
import { useShadowResource } from "./useShadowResource";
import ShadowDetail from "./ShadowDetail.vue";

const props = defineProps<{ filters: DateFilter & { status?: ShadowStatus; keyword?: string } }>();
const selected = ref<number>();
const pageNo = ref(1);
const pageSize = 10;
const { data, failed, loading, load } = useShadowResource(signal =>
  fetchComparisons({ ...props.filters, pageNo: pageNo.value, pageSize }, signal));

watch(() => props.filters, () => { pageNo.value = 1; });
watch([() => props.filters, pageNo], load, { immediate: true });
</script>

<style scoped>
.row { grid-template-columns: minmax(0, 1fr) 64px 76px 76px 140px 62px; }
.target button { max-width: 100%; overflow-wrap: anywhere; }
.target .hint { font-size: 12px; }
.distribution { font-size: 13px; }
@media (max-width: 840px), (min-width: 1081px) and (max-width: 1160px) {
  .row { grid-template-columns: 1fr 1fr minmax(108px, 1.2fr); }
  .target { grid-column: 1 / -1; }
  .result { grid-column: 1; grid-row: 3; }
  .open { grid-column: 2 / -1; justify-self: end; }
  .distribution .hint { font-size: 12px; }
}
</style>
