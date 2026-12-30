<template>
  <el-drawer v-model="open" class="shadow-drawer" title="审查对比详情" size="min(1680px, 100vw)" @closed="emit('close')">
    <div v-if="loading" class="state" role="status">正在加载详情…</div>
    <div v-else-if="failed" class="state" role="alert">
      详情加载失败
      <el-button @click="load">重试</el-button>
    </div>
    <template v-else-if="data">
      <header class="overview">
        <h2>{{ data.targetTitle || data.targetId || data.headSha || '任务 #' + data.originalTaskId }}</h2>
        <p class="hint">
          {{ [data.projectName, '第 ' + data.roundNo + ' 轮', '正式任务 #' + data.originalTaskId,
            data.submitBranch, data.operatorName, data.createdAt].filter(Boolean).join(' · ') }}
          <span v-if="data.headSha" :title="commits.join(' → ')"> · {{ commits.map(sha => sha.slice(0, 8)).join(' → ') }}</span>
        </p>
        <p v-if="data.engineVersion || data.modelName" class="hint">
          影子引擎 {{ data.engineVersion || '—' }} · 模型 {{ data.modelName || '—' }}
        </p>
      </header>
      <ShadowIssue :data="data" />
    </template>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { fetchComparison } from "../../api/shadow";
import { useShadowResource } from "./useShadowResource";
import ShadowIssue from "./ShadowIssue.vue";

const props = defineProps<{ id: number }>();
const emit = defineEmits<{ close: [] }>();
const open = ref(true);
const { data, failed, loading, load } = useShadowResource(signal => fetchComparison(props.id, signal));
const commits = computed(() => [data.value?.baseSha, data.value?.headSha].filter((sha): sha is string => !!sha));
void load();
</script>

<style>
.shadow-page .shadow-drawer .el-drawer__header {
  margin-bottom: 0;
  padding: 14px 20px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.shadow-page .shadow-drawer .el-drawer__body {
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding: 0;
  overflow: hidden;
  background: var(--cr-surface-low);
}
@media (max-width: 760px) {
  .shadow-page .shadow-drawer .el-drawer__body { display: block; overflow: auto; }
}
</style>

<style scoped>
.overview {
  padding: 12px 20px;
  overflow-wrap: anywhere;
  overflow: auto;
  max-height: 26vh;
  flex: none;
  background: var(--cr-surface-paper);
}
.overview h2 { margin-bottom: 4px; color: var(--cr-text); }
@media (max-width: 760px) {
  .overview { max-height: none; padding-inline: 14px; }
}
</style>
