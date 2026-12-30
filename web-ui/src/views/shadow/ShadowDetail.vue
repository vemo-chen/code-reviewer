<template>
  <el-drawer v-model="open" class="shadow-drawer" title="审查对比详情" size="min(960px, 100vw)" @closed="emit('close')">
    <div v-if="loading" class="state" role="status">正在加载详情…</div>
    <div v-else-if="failed" class="state" role="alert">
      详情加载失败
      <el-button @click="load">重试</el-button>
    </div>
    <div v-else-if="data" class="detail">
      <div class="overview">
        <div class="between">
          <h2>{{ data.targetTitle || data.targetId || data.headSha }}</h2>
          <span :class="['badge', data.status]">{{ statusText[data.status] }}</span>
        </div>
        <p class="hint">{{ data.projectName }} · 第 {{ data.roundNo }} 轮 · 正式任务 #{{ data.originalTaskId }}</p>
        <p class="hint">{{ [data.submitBranch, data.operatorName, data.createdAt].filter(Boolean).join(' · ') }}</p>
        <p v-if="data.headSha" class="hint">提交 {{ [data.baseSha, data.headSha].filter(Boolean).join(' → ') }}</p>
        <p class="hint">影子引擎 {{ data.engineVersion || '—' }} · 模型 {{ data.modelName || '—' }}</p>
      </div>
      <div v-if="data.errorMessage || data.status !== 'SUCCESS'" class="note">
        <p>{{ data.errorMessage || '本次影子审查尚无可对比的结果。' }}</p>
        <p v-if="data.nextRetryAt">下次重试 {{ data.nextRetryAt }}</p>
      </div>
      <div class="pair">
        <section v-for="side in sides" :key="side.key" class="summary">
          <h3 :class="side.style">{{ side.name }}</h3>
          <div v-if="side.summary" class="metrics">
            <b>{{ number(side.issueCount) }} 项</b>
            <b>{{ number(side.score) }} 分</b>
            <span>{{ number(side.tokens) }} Token</span>
            <span>{{ duration(side.latencyMs) }}</span>
          </div>
          <p v-if="side.finishedAt" class="hint">完成于 {{ side.finishedAt }}</p>
          <template v-if="side.summary">
            <p v-if="side.summary.riskLevel" class="hint">风险等级 {{ side.summary.riskLevel }}</p>
            <p>{{ side.summary.briefSummary || side.summary.summary || '暂无摘要' }}</p>
            <details v-if="side.summary.scoreReason || side.summary.advice || side.summary.briefSummary && side.summary.summary">
              <summary>完整摘要与建议</summary>
              <p v-if="side.summary.briefSummary">{{ side.summary.summary }}</p>
              <p v-if="side.summary.scoreReason">评分依据　{{ side.summary.scoreReason }}</p>
              <p v-if="side.summary.advice">建议　{{ side.summary.advice }}</p>
            </details>
          </template>
        </section>
      </div>
      <section v-if="data.status === 'SUCCESS' && !data.errorMessage">
        <h2>问题对照</h2>
        <p class="hint">文件、行号、类别和问题描述一致时归为共同问题。仅一侧报告的问题需人工核对。</p>
        <div class="groups" role="group" aria-label="问题分组">
          <el-button v-for="group in groups" :key="group.key" :type="selected === group.key ? 'warning' : 'default'" plain
                  :aria-pressed="selected === group.key" @click="selected = group.key">
            {{ group.label }} {{ group.rows.length }}
          </el-button>
        </div>
        <div v-if="!visibleRows.length" class="state">此分组暂无问题</div>
        <article v-for="(row, index) in visibleRows" :key="selected + index" class="pair issue">
          <section v-for="side in sides" :key="side.key">
            <h3 :class="side.style">{{ side.name }}</h3>
            <ShadowIssue v-if="row[side.key]" :issue="row[side.key]!" />
            <p v-else class="hint">{{ selected === 'PENDING' ? '不参与匹配' : '无对应问题' }}</p>
          </section>
        </article>
      </section>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { fetchComparison } from "../../api/shadow";
import { duration, number, statusText } from "./display";
import { useShadowResource } from "./useShadowResource";
import ShadowIssue from "./ShadowIssue.vue";

const props = defineProps<{ id: number }>();
const emit = defineEmits<{ close: [] }>();
const open = ref(true);
const { data, failed, loading, load } = useShadowResource(signal => fetchComparison(props.id, signal));
const sides = computed(() => {
  const row = data.value;
  if (!row) return [];
  return [
    {
      key: "original", name: "正式 V1", style: "formal", summary: row.original, finishedAt: row.originalFinishedAt,
      issueCount: row.originalIssueCount, score: row.originalScore, tokens: row.originalTokens, latencyMs: row.originalLatencyMs
    },
    {
      key: "shadow", name: "影子 V2", style: "experimental", summary: row.shadow, finishedAt: row.finishedAt,
      issueCount: row.shadowIssueCount, score: row.shadowScore, tokens: row.shadowTokens, latencyMs: row.shadowLatencyMs
    }
  ] as const;
});
const selected = ref("");
const groups = computed(() => {
  const issues = data.value?.issues || [];
  return [
    { key: "SHADOW_ONLY", label: "仅 V2", rows: issues.filter(i => i.kind === "SHADOW_ONLY") },
    { key: "ORIGINAL_ONLY", label: "仅 V1", rows: issues.filter(i => i.kind === "ORIGINAL_ONLY") },
    { key: "COMMON", label: "共同", rows: issues.filter(i => i.kind === "COMMON") },
    { key: "PENDING", label: "待确认", rows: (data.value?.pendingIssues || []).map(shadow => ({ original: null, shadow })) }
  ];
});
const visibleRows = computed(() => groups.value.find(group => group.key === selected.value)?.rows || []);
watch(data, () => { selected.value = groups.value.find(group => group.rows.length)?.key ?? "SHADOW_ONLY"; });
void load();
</script>

<style>
.shadow-page .shadow-drawer .el-drawer__header {
  margin-bottom: 0;
  padding: 14px 20px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.shadow-page .shadow-drawer .el-drawer__body { background: var(--cr-surface-low); }
</style>

<style scoped>
.detail { display: grid; gap: 14px; color: var(--cr-text-soft); grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.detail p { margin-top: 6px; white-space: pre-wrap; line-height: 1.65; }
.detail h2 { color: var(--cr-text); }
.pair { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.overview, .summary, .detail > section { background: var(--cr-surface-paper); border-radius: 10px; padding: 16px; }
.metrics { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 8px; }
.metrics b { color: var(--cr-text); }
summary { margin-top: 8px; cursor: pointer; color: var(--shadow); }
.groups { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
.groups .el-button { margin: 0; }
.issue { padding: 18px 0; border-bottom: 1px solid var(--el-border-color-lighter); }
.note { padding: 12px; background: #fff6e9; border-radius: 6px; }
@media (max-width: 680px) {
  .pair { grid-template-columns: minmax(0, 1fr); }
}
</style>
