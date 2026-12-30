<template>
  <section v-if="access.admin" class="paper">
    <div class="between settings">
      <h2>灰度配置</h2>
      <el-input v-model.trim="query" placeholder="搜索项目或负责人" aria-label="搜索项目或负责人" clearable />
    </div>
    <p class="hint">启用后，项目 Owner 可查看本轮对比和效果分析。影子审查会额外消耗模型额度。</p>
    <div v-if="loading" class="state" role="status">正在加载灰度配置…</div>
    <div v-else-if="failed" class="state" role="alert">
      灰度配置加载失败
      <el-button @click="load">重试</el-button>
    </div>
    <div v-else-if="!results.length" class="state">{{ query ? '没有匹配的项目' : '暂无可配置的项目' }}</div>
    <div v-else class="rows">
      <div class="row head">
        <span>项目与负责人</span><span>影子审查</span><span>抽样比例</span><span>轮次</span><span>启用时间</span>
      </div>
      <div v-for="project in page" :key="project.projectId" class="row">
        <div class="name">
          <strong>{{ project.projectName }}</strong>
          <span v-if="project.active === false" class="hint">（项目已停用）</span>
          <p class="hint">负责人　{{ project.ownerName || '—' }}</p>
        </div>
        <div><span :class="['badge', { SUCCESS: project.enabled }]">{{ project.enabled ? '已启用' : '未启用' }}</span></div>
        <span><span class="mobile-label">抽样比例</span>{{ project.enabled ? project.sampleRate + '%' : '—' }}</span>
        <span><span class="mobile-label">轮次</span>{{ project.roundNo || '—' }}</span>
        <span class="date"><span class="mobile-label">启用时间</span>{{ project.enabledAt || '—' }}</span>
        <button v-if="project.active !== false || project.enabled" type="button"
                class="shadow-action" :aria-label="'配置 ' + project.projectName" @click="edit(project)">
          {{ project.active === false ? '停用' : '配置' }}
        </button>
      </div>
      <el-pagination v-if="results.length > pageSize" v-model:current-page="pageNo" class="pagination"
                     layout="prev, pager, next" :pager-count="5" :total="results.length" :page-size="pageSize" size="small" />
    </div>
    <el-dialog v-model="open" title="配置影子审查" width="min(450px, 92vw)" destroy-on-close
               :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving">
      <form v-if="selected" class="config" @submit.prevent="save">
        <strong>{{ selected.projectName }}</strong>
        <div v-if="selected.active !== false" class="between">
          启用影子审查
          <el-switch v-model="enabled" aria-label="启用影子审查" :disabled="saving" />
        </div>
        <div v-if="enabled" class="between">
          抽样比例 (%)
          <el-input-number v-model="rate" :min="1" :max="100" :precision="0" aria-label="抽样比例" :disabled="saving" />
        </div>
        <p v-if="selected.enabled && !enabled" class="warning">
          停用将取消本轮未完成的影子任务，项目 Owner 将无法查看本轮结果。管理员仍可查看历史记录。
        </p>
        <p v-else-if="enabled" class="hint">
          {{ selected.enabled ? '新比例只影响后续抽样。' : '保存后开启新一轮灰度。' }}正式审查照常执行。
        </p>
        <p v-if="saveError" role="alert" class="warning">配置保存失败，请刷新后重试。</p>
        <div class="actions">
          <el-button :disabled="saving" @click="open = false">取消</el-button>
          <el-button :type="enabled ? 'warning' : 'danger'" native-type="submit" :loading="saving" :disabled="!canSave">
            {{ !enabled && selected.enabled ? '确认停用' : '保存' }}
          </el-button>
        </div>
      </form>
    </el-dialog>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { isAxiosError } from "axios";
import { ElMessage } from "element-plus";
import { fetchShadowProjects, saveShadowProject, type ShadowProject } from "../../api/shadow";
import { useShadowAccess } from "../../stores/shadowAccess";
import { validRate } from "./display";
import { useShadowResource } from "./useShadowResource";

const access = useShadowAccess();
const { data, loading, failed, load } = useShadowResource(fetchShadowProjects);
const query = ref("");
const pageNo = ref(1);
const pageSize = 12;
const results = computed(() => (data.value || []).filter(p =>
  [p.projectName, p.ownerName].some(value => value?.toLowerCase().includes(query.value.toLowerCase()))));
const page = computed(() => results.value.slice((pageNo.value - 1) * pageSize, pageNo.value * pageSize));
const selected = ref<ShadowProject>();
const open = ref(false);
const saving = ref(false);
const saveError = ref(false);
const enabled = ref(false);
const rate = ref<number | undefined>();
const sampleRate = computed(() => enabled.value ? rate.value : selected.value?.sampleRate);
const canSave = computed(() => {
  const project = selected.value;
  if (!access.admin || saving.value || !project || !validRate(sampleRate.value)) return false;
  if (!enabled.value) return project.enabled;
  return project.active !== false && (!project.enabled || rate.value !== project.sampleRate);
});

function edit(project: ShadowProject) {
  if (!access.admin) return;
  selected.value = project;
  enabled.value = project.active !== false && project.enabled;
  rate.value = validRate(project.sampleRate) ? project.sampleRate : 100;
  saveError.value = false;
  open.value = true;
}

async function save() {
  if (!canSave.value || !selected.value || !validRate(sampleRate.value)) return;
  saving.value = true;
  saveError.value = false;
  try {
    await saveShadowProject(selected.value.projectId, { enabled: enabled.value, sampleRate: sampleRate.value });
    open.value = false;
    ElMessage.success("影子审查配置已保存");
    await Promise.all([access.refresh(), load()]);
  } catch (error) {
    if (isAxiosError(error) && error.response?.status === 403) access.clear();
    saveError.value = true;
  } finally {
    saving.value = false;
  }
}

watch(query, () => { pageNo.value = 1; });
if (access.admin) void load();
</script>

<style scoped>
.settings { margin-bottom: 10px; }
.settings .el-input { width: min(56%, 260px); }
.row { grid-template-columns: minmax(0,1fr) 90px 90px 60px 160px 40px; }
.date { font-size: 13px; }
.config { display: grid; gap: 18px; overflow-wrap: anywhere; }
.config .actions { display: flex; justify-content: flex-end; }
.warning { color: #ad3c22; line-height: 1.6; }
.config .el-input-number { max-width: 54%; }
@media (max-width: 840px), (min-width: 1081px) and (max-width: 1160px) {
  .row { grid-template-columns: minmax(0, 1fr) auto auto; }
  .date { grid-column: span 2; }
  .name { grid-column: 1 / -1; }
  .shadow-action { justify-self: end; }
}
</style>
