<template>
  <div v-if="loading" class="paper state" role="status">正在加载效果分析…</div>
  <div v-else-if="failed" class="paper state" role="alert">
    效果分析加载失败
    <el-button @click="load">重试</el-button>
  </div>
  <div v-else-if="!data?.total" class="paper state">暂无影子审查数据</div>
  <template v-else>
    <section class="paper">
      <h2>执行概况</h2>
      <div class="counts">
        <div v-for="(label, key) in labels" :key="key">
          <span class="hint">{{ label }}</span>
          <strong>{{ number(data[key]) }}</strong>
        </div>
      </div>
    </section>
    <section v-if="data.success" class="paper">
      <h2>问题分布</h2>
      <div class="counts issues">
        <div v-for="(label, key) in groups" :key="key">
          <span class="hint">{{ label }}</span>
          <strong>{{ number(data[key]) }}</strong>
        </div>
      </div>
      <p class="hint">同一组审查内，按文件、行号、类别和问题描述一一匹配。待确认项不参与匹配。</p>
    </section>
    <section class="paper">
      <div class="between">
        <h2>成对样本对比</h2>
        <span class="hint">成功 {{ number(data.success) }} 组</span>
      </div>
      <p class="hint">每项指标仅统计两侧均有数值的成功样本。问题数不含待确认项。未做人工标注，无法据此判断检出率或误报率。</p>
      <div v-if="!data.success" class="state">暂无可对比的成对样本</div>
      <div v-else class="charts">
        <article v-for="metric in metrics" :key="metric.key">
          <div class="between">
            <h3>{{ metric.label }}</h3>
            <span class="hint">V2 相对 V1 {{ differenceLabel(data.original[metric.key], data.shadow[metric.key]) }}</span>
          </div>
          <div v-for="side in sides" :key="side.key" :class="['bar', side.style]">
            <span>{{ side.label }}</span>
            <span class="track">
              <span :style="{ width: width(side.key, metric.key) }"></span>
            </span>
            <strong>{{ metric.format(data[side.key][metric.key]) }}</strong>
          </div>
        </article>
      </div>
    </section>
    <section v-if="data.projects.length" class="paper">
      <div class="between">
        <h2>按项目对比</h2>
        <span class="hint"><b class="formal">正式 V1</b> / <b class="experimental">影子 V2</b></span>
      </div>
      <div class="rows">
        <div class="row head">
          <span>项目</span><span>成功 / 总数</span>
          <span v-for="metric in projectMetrics" :key="metric.key">{{ metric.label }}</span>
        </div>
        <div v-for="project in data.projects" :key="project.projectId" class="row">
          <div>
            <strong>{{ project.projectName }}</strong>
            <p v-if="project.success" class="hint">
              仅 V1 {{ number(project.originalOnlyCount) }} · 仅 V2 {{ number(project.shadowOnlyCount) }}
            </p>
          </div>
          <span><span class="mobile-label">成功 / 总数</span>{{ project.success }} / {{ project.total }}</span>
          <span v-for="metric in projectMetrics" :key="metric.key">
            <span class="mobile-label">{{ metric.label }}</span>
            <template v-if="project.success">
              <span class="formal">{{ metric.format(project.original[metric.key]) }}</span>
              /
              <span class="experimental">{{ metric.format(project.shadow[metric.key]) }}</span>
            </template>
            <template v-else>—</template>
          </span>
        </div>
      </div>
    </section>
  </template>
</template>

<script setup lang="ts">
import { watch } from "vue";
import { fetchShadowStats, type DateFilter, type SideStat } from "../../api/shadow";
import { differenceLabel, duration, number } from "./display";
import { useShadowResource } from "./useShadowResource";

const props = defineProps<{ filters: DateFilter }>();
const labels = { total: "全部", success: "成功", pending: "待执行", running: "执行中", failed: "失败", skipped: "已跳过", canceled: "已取消" };
const groups = { commonCount: "共同", originalOnlyCount: "仅 V1", shadowOnlyCount: "仅 V2", pendingCount: "V2 待确认" };
const projectMetrics = [
  { key: "issueCount", label: "问题总数", format: number },
  { key: "avgScore", label: "平均评分", format: number },
  { key: "avgTokens", label: "平均 Token", format: number },
  { key: "avgLatencyMs", label: "平均耗时", format: duration }
] as const;
const metrics = [...projectMetrics, { key: "totalTokens", label: "Token 总量", format: number }] as const;
const sides = [
  { key: "original", label: "正式 V1", style: "formal" },
  { key: "shadow", label: "影子 V2", style: "experimental" }
] as const;
const { data, failed, loading, load } = useShadowResource(signal => fetchShadowStats(props.filters, signal));

function width(side: "original" | "shadow", key: keyof SideStat) {
  const stats = data.value!;
  const max = Math.max(stats.original[key] ?? 0, stats.shadow[key] ?? 0);
  return max ? (stats[side][key] ?? 0) / max * 100 + "%" : "0%";
}

watch(() => props.filters, load, { immediate: true });
</script>

<style scoped>
.issues + .hint, .between + .hint { margin-top: 8px; }
.counts { margin-top: 16px; display: grid; grid-template-columns: repeat(7, 1fr); gap: 16px; }
.counts strong { display: block; font-size: 22px; margin-top: 3px; }
.issues { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.counts div:nth-child(2) strong { color: var(--formal); }
.issues div:nth-child(3) strong { color: var(--shadow); }
.charts { display: grid; gap: 24px 40px; grid-template-columns: repeat(2, minmax(0, 1fr)); margin-top: 22px; }
.bar { display: grid; gap: 12px; grid-template-columns: auto 1fr minmax(95px, auto); align-items: center; font-size: 13px; margin-top: 9px; }
.track, .track span { height: 8px; border-radius: 3px; display: block; }
.track { background: var(--cr-surface-low); }
.track span { background: currentColor; }
.experimental .track span { background: #f29829; }
.bar strong { text-align: right; }
.row { grid-template-columns: 1.4fr .8fr .85fr 1fr 1.5fr 1.4fr; font-size: 13px; }
@media (max-width: 840px), (min-width: 1081px) and (max-width: 1160px) {
  .row { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .charts { grid-template-columns: minmax(0, 1fr); }
  .counts { grid-template-columns: repeat(4, minmax(0, 1fr)); }
}
@media (max-width: 480px) {
  .counts strong { font-size: 17px; }
  .bar { gap: 6px; }
}
</style>
