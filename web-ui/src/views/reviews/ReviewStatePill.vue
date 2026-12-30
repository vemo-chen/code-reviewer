<template>
  <span :class="['state-pill', tone]">
    <slot>{{ kind === "task" ? formatTaskStatus(value) : value || "--" }}</slot>
  </span>
</template>

<script setup lang="ts">
import { computed } from "vue";

const props = defineProps<{ kind?: "task" | "risk"; value?: string | null }>();
const tone = computed(() => {
  if (props.kind === "task") return taskStatusClass(props.value);
  if (props.kind === "risk") return riskLevelClass(props.value);
  return "";
});

const formatTaskStatus = (status: string | null | undefined) => {
  const normalized = (status || "").toUpperCase();
  if (normalized === "PENDING") {
    return "待执行";
  }
  if (normalized === "RUNNING") {
    return "执行中";
  }
  if (normalized === "SUCCESS") {
    return "成功";
  }
  if (normalized === "FAILED") {
    return "失败";
  }
  if (normalized === "SKIPPED") {
    return "已跳过";
  }
  if (normalized === "CANCELED") {
    return "已取消";
  }
  return "--";
};

const taskStatusClass = (status: string | null | undefined) => {
  const normalized = (status || "").toUpperCase();
  if (normalized === "SUCCESS") {
    return "is-success";
  }
  if (normalized === "FAILED") {
    return "is-danger";
  }
  if (normalized === "RUNNING") {
    return "is-processing";
  }
  return "is-neutral";
};

const riskLevelClass = (riskLevel: string | null | undefined) => {
  const normalized = (riskLevel || "").toUpperCase();
  if (normalized === "HIGH" || normalized === "CRITICAL") {
    return "is-danger";
  }
  if (normalized === "MEDIUM") {
    return "is-warning";
  }
  if (normalized === "LOW") {
    return "is-success";
  }
  return "is-neutral";
};
</script>

<style scoped>
.state-pill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 0;
  border: 1px solid currentColor;
  border-radius: 4px;
  padding: 0 7px;
  background: #ffffff;
  font-size: 12px;
  font-weight: 500;
  line-height: 20px;
  letter-spacing: 0;
  text-transform: none;
}

.state-pill.is-success {
  color: #389e0d;
  border-color: #b7eb8f;
  background: #f6ffed;
}

.state-pill.is-warning {
  color: var(--cr-primary-deep);
  border-color: #ffd591;
  background: #fff7e6;
}

.state-pill.is-processing {
  color: #0958d9;
  border-color: #91caff;
  background: #e6f4ff;
}

.state-pill.is-danger {
  color: #b32222;
  border-color: #ffccc7;
  background: #fff2f0;
}

.state-pill.is-neutral {
  color: #606266;
  border-color: #e9ebec;
  background: #ffffff;
}
</style>
