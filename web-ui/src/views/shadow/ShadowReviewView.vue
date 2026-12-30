<template>
  <section v-if="access.visible" :key="access.scope" class="shadow-page">
    <header class="shadow-top">
      <div>
        <h1>影子审查</h1>
        <p class="hint">正式审查完成后，抽样运行 V2。影子结果仅供对比，不回写代码平台或发送通知。</p>
      </div>
      <el-button :icon="Refresh" :loading="refreshing" @click="refresh">刷新</el-button>
    </header>
    <nav class="shadow-tabs" aria-label="影子审查视图">
      <button v-for="item in tabs" :key="item" type="button"
              :aria-pressed="tab === item" @click="tab = item">{{ item }}</button>
    </nav>
    <ShadowSettings v-if="tab === '灰度配置' && access.admin" :key="refreshId" />
    <template v-else>
      <form class="shadow-filters" @submit.prevent="search">
        <el-select v-model="projectId" aria-label="项目" placeholder="全部项目" filterable clearable>
          <el-option v-for="p in access.projects" :key="p.projectId" :value="p.projectId" :label="p.projectName" />
        </el-select>
        <template v-if="tab === '审查对比'">
          <el-select v-model="status" aria-label="影子状态" placeholder="全部状态" clearable>
            <el-option v-for="(label, key) in statusText" :key="key" :value="key" :label="label" />
          </el-select>
          <el-input v-model.trim="keyword" maxlength="128" placeholder="标题、提交、分支或提交人" aria-label="关键词" clearable />
        </template>
        <div class="date-fields">
          <span>创建日期</span>
          <input v-model="startDate" aria-label="开始日期" type="date" min="1000-01-01" :max="endDate || '9998-12-31'" />
          至
          <input v-model="endDate" aria-label="结束日期" type="date" :min="startDate || '1000-01-01'" max="9998-12-31" />
        </div>
        <div>
          <el-button type="warning" native-type="submit">查询</el-button>
          <el-button @click="reset">重置</el-button>
        </div>
      </form>
      <ShadowComparisons v-if="tab === '审查对比'" :key="refreshId" :filters="filters" />
      <ShadowAnalysis v-else :key="refreshId" :filters="dateFilter" />
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from "vue";
import { Refresh } from "@element-plus/icons-vue";
import { useShadowAccess } from "../../stores/shadowAccess";
import type { DateFilter, ShadowStatus } from "../../api/shadow";
import { statusText } from "./display";
import ShadowComparisons from "./ShadowComparisons.vue";
import ShadowAnalysis from "./ShadowAnalysis.vue";
import ShadowSettings from "./ShadowSettings.vue";

const access = useShadowAccess();
const tabs = computed(() => access.admin ? ["审查对比", "效果分析", "灰度配置"] : ["审查对比", "效果分析"]);
const tab = ref("审查对比");
const projectId = ref<number>();
const status = ref<ShadowStatus>();
const startDate = ref("");
const endDate = ref("");
const keyword = ref("");
const filters = ref<DateFilter & { status?: ShadowStatus; keyword?: string }>({});
const dateFilter = computed(() => {
  const { projectId, startDate, endDate } = filters.value;
  return { projectId, startDate, endDate };
});
const refreshing = ref(false);
const refreshId = ref(0);

function search() {
  filters.value = {
    projectId: projectId.value || undefined,
    startDate: startDate.value || undefined,
    endDate: endDate.value || undefined,
    keyword: keyword.value || undefined,
    status: status.value || undefined
  };
}

function reset() {
  projectId.value = status.value = undefined;
  startDate.value = endDate.value = keyword.value = "";
  search();
}

async function refresh() {
  refreshing.value = true;
  if (await access.refresh()) refreshId.value++;
  refreshing.value = false;
}

let checkAccess: number;
onMounted(() => {
  checkAccess = window.setInterval(() => {
    if (!document.hidden) void access.refresh();
  }, 60_000);
});
onUnmounted(() => window.clearInterval(checkAccess));

watch(() => access.scope, () => {
  tab.value = "审查对比";
  reset();
});

watch(tab, () => {
  const active = filters.value;
  projectId.value = active.projectId;
  startDate.value = active.startDate ?? "";
  endDate.value = active.endDate ?? "";
  keyword.value = active.keyword ?? "";
  status.value = active.status;
});
</script>

<style>
.shadow-page {
  --muted: #766d63;
  --line: #ebe9e1;
  --formal: #22685e;
  --shadow: #985200;
  --el-color-primary: var(--cr-primary-deep);
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 18px;
  font-size: 14px;
  font-variant-numeric: tabular-nums;
}
.shadow-page :is(h1,h2,h3,p) { margin: 0; }
.shadow-page h1 { font-size: 24px; }
.shadow-page h2 { font-size: 16px; }
.shadow-page h3 { font-size: 14px; }
.shadow-page .hint { color: var(--muted); font-size: 13px; line-height: 1.6; }
.shadow-top, .shadow-page .between { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.shadow-top p { margin-top: 5px; }
.shadow-tabs { display: flex; gap: 28px; border-bottom: 1px solid var(--line); }
.shadow-tabs button {
  background: transparent;
  color: var(--cr-text-soft);
  font-weight: 600;
  padding: 4px 0 12px;
  border: 0;
  border-bottom: 3px solid transparent;
  cursor: pointer;
}
.shadow-tabs button:hover, .shadow-tabs button[aria-pressed=true] { color: var(--shadow); border-color: var(--cr-primary); }
.shadow-filters {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  padding: 16px;
  border-radius: 8px;
  background: var(--cr-surface-low);
}
.shadow-filters .el-select { flex: 1 1 135px; min-width: 0; }
.shadow-filters .el-input { flex: 2 1 220px; min-width: 0; }
.shadow-filters .date-fields { display: flex; align-items: center; gap: 6px; font-size: 13px; color: var(--cr-text-soft); }
.shadow-filters input[type=date] {
  flex: 1;
  min-width: 0;
  height: 32px;
  background: white;
  border: 1px solid #dcdfe6;
  border-radius: 4px;
  padding: 0 6px;
  color: var(--cr-text-soft);
}
.shadow-page .paper {
  border-radius: 10px;
  padding: 20px;
  background: white;
  border: 1px solid var(--line);
  box-shadow: var(--cr-shadow-card);
  overflow-wrap: anywhere;
}
.shadow-page .state {
  min-height: 200px;
  display: flex;
  justify-content: center;
  align-items: center;
  flex-direction: column;
  gap: 10px;
  color: var(--muted);
}
.shadow-page .formal { color: var(--formal); }
.shadow-page .experimental { color: var(--shadow); }
.shadow-page .badge {
  display: inline-flex;
  align-items: center;
  font-size: 12px;
  font-weight: 600;
  background: var(--cr-surface-low);
  color: var(--muted);
  padding: 4px 9px;
  border-radius: 6px;
  white-space: nowrap;
}
.shadow-page .badge.SUCCESS { background: #e2f4ed; color: #196454; }
.shadow-page .badge.FAILED { background: #fcebea; color: #ac3628; }
.shadow-page .badge.RUNNING, .shadow-page .badge.PENDING { background: #fff3de; color: var(--shadow); }
.shadow-page .shadow-action {
  background: transparent;
  color: var(--shadow);
  padding: 6px 0;
  border: 0;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
  text-align: left;
}
.shadow-page .shadow-action:hover { text-decoration: underline; }
.shadow-page .rows { margin-top: 14px; }
.shadow-page .row {
  display: grid;
  gap: 14px;
  align-items: center;
  padding: 16px 10px;
  border-bottom: 1px solid var(--line);
}
.shadow-page .row.head {
  padding: 12px 10px;
  border: none;
  border-radius: 6px;
  background: var(--cr-surface-low);
  font-size: 12px;
  font-weight: 600;
  color: var(--cr-text-soft);
}
.shadow-page .row:last-child { border-bottom: 0; }
.shadow-page .mobile-label { display: none; }
.shadow-page .pagination { margin-top: 16px; justify-content: flex-end; }
@media (max-width: 840px), (min-width: 1081px) and (max-width: 1160px) {
  .shadow-page .row.head { display: none; }
  .shadow-page .mobile-label { display: block; color: var(--muted); font-size: 12px; margin-bottom: 5px; }
  .shadow-page .row { padding: 16px 0; gap: 12px; }
}
@media (max-width: 720px) {
  .body-shell:has(.shadow-page) .nav-list { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .body-shell:has(.shadow-page) .nav-item { padding: 8px 0; justify-content: center; font-size: 13px; }
}
@media (max-width: 600px) {
  .shadow-page { gap: 12px; }
  .shadow-top { align-items: flex-start; }
  .shadow-page h1 { font-size: 21px; }
  .shadow-top p { font-size: 12px; }
  .shadow-tabs { gap: 22px; }
  .shadow-filters { padding: 10px; gap: 8px; }
  .shadow-filters .el-select { flex-basis: 40%; }
  .shadow-filters .date-fields { width: 100%; flex-wrap: wrap; }
  .shadow-filters .date-fields span { width: 100%; }
  .shadow-filters input[type=date] { width: 0; padding: 0 2px; font-size: 12px; }
  .shadow-page .paper { padding: 14px; }
  .shadow-page .pagination { justify-content: center; }
}
</style>
