<template>
  <div class="issue-body">
    <p class="location">{{ issue.filePath || '未定位文件' }}<span v-if="issue.line != null">:{{ issue.line }}</span></p>
    <p class="hint">{{ [issue.severity, issue.category, issue.evidenceType, issue.confidence == null ? '' : '置信度 ' + issue.confidence].filter(Boolean).join(' · ') }}</p>
    <p>{{ issue.message || '未提供问题描述' }}</p>
    <p v-if="issue.suggestion"><b>建议</b>　{{ issue.suggestion }}</p>
    <details v-if="issue.existingCode || issue.suggestedCode">
      <summary>查看代码</summary>
      <template v-if="issue.existingCode">
        <p class="hint">现有代码 {{ [issue.codeStartLine, issue.codeEndLine].filter(Boolean).join('–') }}</p>
        <pre>{{ issue.existingCode }}</pre>
      </template>
      <template v-if="issue.suggestedCode">
        <p class="hint">建议代码</p>
        <pre>{{ issue.suggestedCode }}</pre>
      </template>
    </details>
  </div>
</template>

<script setup lang="ts">
import type { Issue } from "../../api/shadow";
defineProps<{ issue: Issue }>();
</script>

<style scoped>
.issue-body p { white-space: pre-wrap; line-height: 1.6; margin-top: 7px; }
.location { font-family: monospace; color: var(--cr-text); }
.location span { white-space: nowrap; }
summary { margin-top: 8px; color: var(--shadow); cursor: pointer; }
pre { margin: 6px 0 0; padding: 12px; border-radius: 6px; background: #292e30; color: #f3f4ef; overflow: auto; }
</style>
