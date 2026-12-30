<template>
  <template v-if="access.admin">
    <section class="query-panel">
      <el-form inline @submit.prevent>
        <el-form-item class="keyword">
          <el-input v-model.trim="query" placeholder="搜索项目或负责人" aria-label="搜索项目或负责人" clearable />
        </el-form-item>
        <el-form-item>
          <el-select v-model="enabledFilter" placeholder="启用状态" aria-label="影子审查状态" clearable>
            <el-option label="已启用" :value="true" />
            <el-option label="未启用" :value="false" />
          </el-select>
        </el-form-item>
        <el-form-item class="actions">
          <el-button @click="query = ''; enabledFilter = undefined">重置</el-button>
        </el-form-item>
      </el-form>
      <p class="hint">V2 对已完成的正式审查按比例抽样，会额外消耗模型额度。项目 Owner 可查看本轮结果。影子审查不回写代码平台，也不发送通知。</p>
    </section>
    <section class="table-panel" :aria-busy="loading">
      <div v-if="failed" class="state" role="alert">
        灰度配置加载失败
        <el-button @click="load">重试</el-button>
      </div>
      <template v-else>
        <el-table v-loading="loading" :data="page" stripe row-key="projectId" element-loading-text="正在加载灰度配置"
                  :empty-text="query || enabledFilter != null ? '没有匹配的项目' : '暂无可配置的项目'">
          <el-table-column label="项目名称" :min-width="compact ? 152 : 130">
            <template #default="{ row }">
              {{ row.projectName }}
              <span v-if="row.active === false" class="hint">项目已停用</span>
              <template v-if="compact">
                <span class="hint">负责人　{{ row.ownerName || '—' }}</span>
                <span :class="['badge', { SUCCESS: row.enabled }]">{{ row.enabled ? '已启用' : '未启用' }}</span>
                <span v-if="row.enabled" class="hint">抽样比例 {{ row.sampleRate }}%</span>
                <span v-if="row.roundNo" class="hint">第 {{ row.roundNo }} 轮</span>
                <span v-if="row.enabledAt" class="hint">启用时间 {{ row.enabledAt }}</span>
              </template>
            </template>
          </el-table-column>
          <template v-if="!compact">
            <el-table-column label="负责人" min-width="81">
              <template #default="{ row }">{{ row.ownerName || '—' }}</template>
            </el-table-column>
            <el-table-column label="影子审查" min-width="82">
              <template #default="{ row }">
                <span :class="['badge', { SUCCESS: row.enabled }]">{{ row.enabled ? '已启用' : '未启用' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="抽样比例" min-width="76">
              <template #default="{ row }">{{ row.enabled ? row.sampleRate + '%' : '—' }}</template>
            </el-table-column>
            <el-table-column label="轮次" min-width="60">
              <template #default="{ row }">{{ row.roundNo || '—' }}</template>
            </el-table-column>
            <el-table-column label="启用时间" min-width="135">
              <template #default="{ row }">{{ row.enabledAt || '—' }}</template>
            </el-table-column>
          </template>
          <el-table-column label="操作" width="76" fixed="right">
            <template #default="{ row }">
              <el-button v-if="row.active !== false || row.enabled" link class="table-action"
                         :aria-label="(row.active === false ? '停用 ' : '配置 ') + row.projectName" @click="edit(row)">
                {{ row.active === false ? '停用' : '配置' }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <ShadowPagination v-if="data" v-model:page="pageNo" v-model:size="pageSize" :total="results.length" />
      </template>
    </section>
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
          <el-button :type="!enabled && selected.enabled ? 'danger' : 'warning'" native-type="submit" :loading="saving" :disabled="!canSave">
            {{ !enabled && selected.enabled ? '确认停用' : '保存' }}
          </el-button>
        </div>
      </form>
    </el-dialog>
  </template>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { isAxiosError } from "axios";
import { ElMessage } from "element-plus";
import { fetchShadowProjects, saveShadowProject, type ShadowProject } from "../../api/shadow";
import { useShadowAccess } from "../../stores/shadowAccess";
import { useCompactActions } from "../useCompactActions";
import ShadowPagination from "./ShadowPagination.vue";
import { validRate } from "./display";
import { useShadowResource } from "./useShadowResource";

const access = useShadowAccess();
const { data, loading, failed, load } = useShadowResource(fetchShadowProjects);
const compact = useCompactActions();
const query = ref("");
const enabledFilter = ref<boolean>();
const pageNo = ref(1);
const pageSize = ref(10);
const results = computed(() => (data.value || []).filter(p =>
  (enabledFilter.value == null || p.enabled === enabledFilter.value)
  && [p.projectName, p.ownerName].some(value => value?.toLowerCase().includes(query.value.toLowerCase()))));
const page = computed(() => results.value.slice((pageNo.value - 1) * pageSize.value, pageNo.value * pageSize.value));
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

watch([query, enabledFilter], () => { pageNo.value = 1; });
watch(data, projects => {
  if (projects) pageNo.value = Math.min(pageNo.value, Math.max(1, Math.ceil(results.value.length / pageSize.value)));
});
if (access.admin) void load();
</script>

<style scoped>
.config { display: grid; gap: 18px; overflow-wrap: anywhere; }
.config .actions { display: flex; justify-content: flex-end; }
.warning { color: #ad3c22; line-height: 1.6; }
.config .el-input-number { max-width: 54%; }
</style>
