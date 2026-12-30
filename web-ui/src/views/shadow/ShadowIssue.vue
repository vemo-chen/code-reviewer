<template>
  <div class="reports">
    <section v-for="side in sides" :key="side.key" class="report-column" :aria-label="side.name">
      <header class="report-header">
        <h3 :class="side.style">{{ side.name }}</h3>
        <template v-if="Array.isArray(side.report?.comments)">
          <strong>{{ number(side.report.comments.length) }} 项问题</strong>
          <span>{{ number(side.tokens) }} Token · {{ duration(side.latencyMs) }}</span>
          <span v-if="side.finishedAt" class="finished">完成于 {{ side.finishedAt }}</span>
        </template>
        <span v-else-if="side.key === 'shadow' && data.status !== 'SUCCESS'" :class="['badge', data.status]">{{ statusText[data.status] }}</span>
      </header>
      <div v-if="side.report && Array.isArray(side.report.comments)" class="report-scroll" tabindex="0"
           role="region" :aria-label="side.name + ' 报告'">
        <ReviewReport :report="side.report" />
      </div>
      <div v-else-if="side.key === 'shadow' && data.status !== 'SUCCESS'" class="state" role="status">
        <span>{{ data.errorMessage || '影子审查' + statusText[data.status] }}</span>
        <span v-if="data.nextRetryAt">下次重试 {{ data.nextRetryAt }}</span>
      </div>
      <div v-else class="state" role="alert">{{ side.name }} 审查快照不可用</div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed } from "vue";
import type { ComparisonDetail } from "../../api/shadow";
import ReviewReport from "../reviews/ReviewReport.vue";
import { duration, number, statusText } from "./display";

const props = defineProps<{ data: ComparisonDetail }>();
const sides = computed(() => [
  {
    key: "original", name: "正式 V1", style: "formal", report: props.data.original,
    tokens: props.data.originalTokens, latencyMs: props.data.originalLatencyMs, finishedAt: props.data.originalFinishedAt
  },
  {
    key: "shadow", name: "影子 V2", style: "experimental", report: props.data.shadow,
    tokens: props.data.shadowTokens, latencyMs: props.data.shadowLatencyMs, finishedAt: props.data.finishedAt
  }
]);
</script>

<style scoped>
.reports {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  grid-template-rows: minmax(0, 1fr);
  flex: 1;
  min-height: 0;
  padding: 14px;
  gap: 14px;
  overflow-wrap: anywhere;
}
.report-column {
  display: flex;
  flex-direction: column;
  min-width: 0;
  border-radius: 10px;
  background: var(--cr-surface-paper);
}
.report-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 14px;
  padding: 14px 16px;
  color: var(--muted);
  font-size: 12px;
}
.report-header h3 { font-size: 16px; }
.report-header strong { color: var(--cr-text); }
.finished { margin-left: auto; }
.report-scroll {
  min-height: 0;
  padding: 0 12px 12px;
  overflow: auto;
  overscroll-behavior: contain;
}
.report-scroll:focus-visible { outline: 2px solid var(--cr-primary); outline-offset: -2px; }
@media (max-width: 760px) {
  .reports { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto; padding: 8px; }
  .report-header { position: sticky; top: 0; z-index: 1; background: var(--cr-surface-paper); padding: 12px; }
  .finished { margin-left: 0; }
  .report-scroll { overflow: visible; padding: 0 8px 8px; }
}
</style>
