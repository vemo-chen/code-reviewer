<template>
  <div v-if="loading" class="table-panel state" role="status">正在加载效果分析…</div>
  <div v-else-if="failed" class="table-panel state" role="alert">
    效果分析加载失败
    <el-button @click="load">重试</el-button>
  </div>
  <div v-else-if="!data?.total" class="table-panel state">
    暂无影子审查数据
    <span class="hint">项目有影子审查记录后，这里会显示执行情况、问题分布和模型消耗。</span>
  </div>
  <template v-else>
    <section class="table-panel">
      <h2>执行概况</h2>
      <div class="counts">
        <div v-for="(label, key) in labels" :key="key">
          <span class="hint">{{ label }}</span>
          <strong>{{ number(data[key]) }}</strong>
        </div>
      </div>
    </section>
    <section v-if="data.success" class="table-panel">
      <h2>问题分布</h2>
      <div class="counts issues">
        <div v-for="(label, key) in groups" :key="key">
          <span class="hint">{{ label }}</span>
          <strong>{{ number(data[key]) }}</strong>
        </div>
      </div>
      <p class="hint">同一组审查内，按文件、行号、类别和问题描述一一匹配。待确认项不参与匹配。</p>
    </section>
    <section class="table-panel">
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
    <section v-if="data.projects.length" class="table-panel">
      <div class="between">
        <h2>按项目对比</h2>
        <span class="hint"><b class="formal">正式 V1</b> / <b class="experimental">影子 V2</b></span>
      </div>
      <el-table :data="data.projects" row-key="projectId" stripe class="project-table">
        <el-table-column label="项目名称" :min-width="compact ? 200 : 132">
          <template #default="{ row }">
            {{ row.projectName }}
            <span v-if="row.success" class="hint">仅 V1 {{ number(row.originalOnlyCount) }} · 仅 V2 {{ number(row.shadowOnlyCount) }}</span>
            <template v-if="compact">
              <div class="between"><span>成功 / 总数</span>{{ row.success }} / {{ row.total }}</div>
              <template v-if="row.success">
                <div v-for="metric in projectMetrics" :key="metric.key" class="between">
                  <span>{{ metric.label }}</span>
                  <span>
                    <span class="formal">{{ metric.format(row.original[metric.key]) }}</span> /
                    <span class="experimental">{{ metric.format(row.shadow[metric.key]) }}</span>
                  </span>
                </div>
              </template>
            </template>
          </template>
        </el-table-column>
        <template v-if="!compact">
          <el-table-column label="成功 / 总数" width="106">
            <template #default="{ row }">{{ row.success }} / {{ row.total }}</template>
          </el-table-column>
          <el-table-column v-for="metric in projectMetrics" :key="metric.key" :label="metric.label" min-width="100">
            <template #default="{ row }">
              <template v-if="row.success">
                <span class="formal">{{ metric.format(row.original[metric.key]) }}</span> /
                <span class="experimental">{{ metric.format(row.shadow[metric.key]) }}</span>
              </template>
              <template v-else>—</template>
            </template>
          </el-table-column>
        </template>
      </el-table>
    </section>
  </template>
</template>

<script setup lang="ts">
import { watch } from "vue";
import { fetchShadowStats, type DateFilter, type SideStat } from "../../api/shadow";
import { useCompactActions } from "../useCompactActions";
import { differenceLabel, duration, number } from "./display";
import { useShadowResource } from "./useShadowResource";

const props = defineProps<{ filters: DateFilter }>();
const compact = useCompactActions();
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
.counts { margin-top: 16px; display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); gap: 16px; }
.counts strong { display: block; font-size: 22px; margin-top: 3px; }
.issues { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.counts div:nth-child(2) strong { color: var(--formal); }
.issues div:nth-child(3) strong { color: var(--shadow); }
.charts { display: grid; gap: 24px 40px; grid-template-columns: repeat(2, minmax(0, 1fr)); margin-top: 22px; }
.bar { display: grid; gap: 12px; grid-template-columns: auto 1fr minmax(95px, auto); align-items: center; font-size: 13px; margin-top: 9px; }
.track, .track span { height: 6px; border-radius: 999px; display: block; }
.track { background: var(--cr-surface-low); }
.track span { background: currentColor; }
.experimental .track span { background: var(--cr-primary); }
.bar strong { text-align: right; }
.project-table { margin-top: 16px; }
@media (max-width: 840px), (min-width: 1081px) and (max-width: 1160px) {
  .charts { grid-template-columns: minmax(0, 1fr); }
  .counts { grid-template-columns: repeat(4, minmax(0, 1fr)); }
}
@media (max-width: 480px) {
  .counts { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .counts strong { font-size: 20px; }
  .bar { gap: 6px; }
}
</style>
