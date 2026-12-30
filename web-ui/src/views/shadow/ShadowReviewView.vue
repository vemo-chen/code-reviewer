<template>
  <section v-if="access.visible" :key="access.scope" class="list-page shadow-page" aria-label="影子审查">
    <el-tabs v-model="tab" class="page-tabs">
      <el-tab-pane v-for="item in tabs" :key="item" :label="item" :name="item">
        <template v-if="tab === item">
          <ShadowSettings v-if="item === '灰度配置' && access.admin" :key="refreshId" />
          <template v-else>
            <section class="query-panel">
              <el-form inline @submit.prevent="search">
                <el-form-item>
                  <el-select v-model="projectId" aria-label="项目" placeholder="选择项目" filterable clearable>
                    <el-option v-for="p in access.projects" :key="p.projectId" :value="p.projectId" :label="p.projectName" />
                  </el-select>
                </el-form-item>
                <template v-if="item === '审查对比'">
                  <el-form-item>
                    <el-select v-model="status" aria-label="影子状态" placeholder="影子状态" clearable>
                      <el-option v-for="(label, key) in statusText" :key="key" :value="key" :label="label" />
                    </el-select>
                  </el-form-item>
                  <el-form-item class="keyword">
                    <el-input v-model.trim="keyword" maxlength="128" placeholder="标题、提交、分支或提交人" aria-label="关键词" clearable />
                  </el-form-item>
                </template>
                <el-form-item class="date-fields">
                  <el-date-picker v-model="startDate" type="date" value-format="YYYY-MM-DD" placeholder="开始日期"
                                  aria-label="创建开始日期" :disabled-date="(day: Date) => outsideRange(day, undefined, endDate)" />
                  <span>至</span>
                  <el-date-picker v-model="endDate" type="date" value-format="YYYY-MM-DD" placeholder="结束日期"
                                  aria-label="创建结束日期" :disabled-date="(day: Date) => outsideRange(day, startDate)" />
                </el-form-item>
                <el-form-item class="actions">
                  <el-button type="warning" native-type="submit">查询</el-button>
                  <el-button @click="reset">重置</el-button>
                </el-form-item>
              </el-form>
              <p v-if="!access.admin" class="hint">仅显示你负责的项目在本轮灰度中的审查结果。</p>
            </section>
            <ShadowComparisons v-if="item === '审查对比'" :key="refreshId" :filters="filters" />
            <ShadowAnalysis v-else :key="refreshId" :filters="dateFilter" />
          </template>
        </template>
      </el-tab-pane>
    </el-tabs>
    <el-button class="refresh" :icon="Refresh" :loading="refreshing" aria-label="刷新" title="刷新" @click="refresh">
      <span>刷新</span>
    </el-button>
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

function outsideRange(day: Date, start?: string, end?: string) {
  return day.getFullYear() < 1000 || day.getFullYear() > 9998
    || (!!start && day < new Date(start + "T00:00:00"))
    || (!!end && day > new Date(end + "T00:00:00"));
}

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
  --muted: rgba(86, 67, 52, 0.74);
  --formal: #22685e;
  --shadow: var(--cr-primary-deep);
  --el-color-primary: var(--cr-primary);
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  padding: 0 6px;
  font-size: 14px;
  font-variant-numeric: tabular-nums;
}
.shadow-page :is(h2, h3, p) { margin: 0; }
.shadow-page h2 { font-size: 16px; }
.shadow-page h3 { font-size: 14px; }
.shadow-page .hint { color: var(--muted); font-size: 13px; line-height: 1.6; }
.shadow-page .between { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.shadow-page .page-tabs { min-width: 0; }
.shadow-page .page-tabs > .el-tabs__header { margin: 0 0 18px; }
.shadow-page .page-tabs > .el-tabs__header .el-tabs__nav-wrap { padding-right: 92px; }
.shadow-page .page-tabs .el-tabs__nav-wrap::after { background: rgba(231, 223, 214, 0.82); }
.shadow-page .page-tabs .el-tabs__item { height: 42px; color: var(--cr-text-soft); font-size: 15px; font-weight: 700; }
.shadow-page .page-tabs .el-tabs__item.is-active { color: var(--cr-primary); }
.shadow-page .refresh { position: absolute; top: 0; right: 6px; }
.shadow-page .el-tab-pane { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.shadow-page .query-panel, .shadow-page .table-panel {
  padding: 20px 22px;
  border-radius: 16px;
  background: var(--cr-surface-paper);
  box-shadow: var(--cr-shadow-card);
  min-width: 0;
  overflow-wrap: anywhere;
}
.shadow-page .query-panel .el-form { display: flex; flex-wrap: wrap; gap: 12px 16px; }
.shadow-page .query-panel .el-form-item { width: 164px; margin: 0; }
.shadow-page .query-panel .el-form-item__content { min-width: 0; }
.shadow-page .query-panel .keyword { width: 222px; }
.shadow-page .query-panel .date-fields { width: 316px; }
.shadow-page .date-fields .el-form-item__content { gap: 8px; flex-wrap: nowrap; color: var(--cr-text-soft); }
.shadow-page .date-fields .el-date-editor { flex: 1; width: 0; min-width: 0; }
.shadow-page .query-panel .actions { width: auto; }
.shadow-page .query-panel .hint { margin-top: 12px; }
.shadow-page .state {
  min-height: 120px;
  display: flex;
  justify-content: center;
  align-items: center;
  flex-direction: column;
  gap: 8px;
  text-align: center;
  line-height: 1.6;
  color: var(--muted);
}
.shadow-page .formal { color: var(--formal); }
.shadow-page .experimental { color: var(--shadow); }
.shadow-page .badge {
  display: inline-flex;
  align-items: center;
  padding: 0 7px;
  border: 1px solid #e9ebec;
  border-radius: 4px;
  background: white;
  color: #606266;
  font-size: 12px;
  line-height: 20px;
  font-weight: 500;
  white-space: nowrap;
}
.shadow-page .badge.SUCCESS { color: #389e0d; border-color: #b7eb8f; background: #f6ffed; }
.shadow-page .badge.FAILED { color: #b32222; border-color: #ffccc7; background: #fff2f0; }
.shadow-page .badge.RUNNING { color: #0958d9; border-color: #91caff; background: #e6f4ff; }
.shadow-page .table-action.el-button.is-link {
  height: 22px;
  padding: 0 7px;
  border: 1px solid #e9ebec;
  border-radius: 4px;
  background: white;
  color: #303133;
  font-size: 12px;
  font-weight: 500;
}
.shadow-page .table-action.el-button.is-link:is(:hover, :focus-visible) {
  border-color: var(--cr-primary);
  background: rgba(255, 140, 0, 0.06);
  color: var(--cr-primary);
}
.shadow-page .el-table .hint { display: block; font-size: 12px; }
@media (min-width: 721px) and (max-width: 1060px), (min-width: 1081px) and (max-width: 1359px) {
  .shadow-page .el-table .cell { padding-inline: 6px; font-size: 13px; }
}
@media (min-width: 1360px) and (max-width: 1439px) {
  .shadow-page .query-panel .el-form { column-gap: 10px; }
  .shadow-page .query-panel .el-form-item:not(.actions, .keyword, .date-fields) { width: 146px; }
  .shadow-page .query-panel .keyword { width: 208px; }
  .shadow-page .query-panel .date-fields { width: 300px; }
}
@media (max-width: 1080px) {
  .shadow-page { padding: 0; }
  .shadow-page .refresh { right: 0; }
}
@media (max-width: 720px) {
  .body-shell:has(.shadow-page) .nav-list { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .body-shell:has(.shadow-page) .nav-item { padding: 8px 0; justify-content: center; font-size: 13px; gap: 4px; }
  .shadow-page .page-tabs > .el-tabs__header .el-tabs__nav-wrap { padding-right: 42px; }
  .shadow-page .page-tabs .el-tabs__item { padding-inline: 10px; font-size: 14px; }
  .shadow-page .refresh { padding: 8px; }
  .shadow-page .refresh > span { display: none; }
  .shadow-page .query-panel, .shadow-page .table-panel { padding: 14px; }
  .shadow-page .query-panel .el-form { gap: 10px; }
  .shadow-page .query-panel .el-form-item { width: calc(50% - 5px); flex-grow: 1; }
  .shadow-page .query-panel :is(.keyword, .date-fields) { width: 100%; }
  .shadow-page .date-fields .el-input__wrapper { padding-inline: 6px; }
  .shadow-page .date-fields .el-input__prefix-inner > .el-icon { margin-right: 4px; }
  .shadow-page .table-action.el-button.is-link { min-height: 30px; }
}
</style>
