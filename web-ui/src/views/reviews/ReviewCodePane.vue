<template>
  <section :class="['code-pane', 'code-pane--' + kind]">
    <header>
      <span>{{ title }}</span>
      <el-select
        :model-value="resolvedLanguage"
        :aria-label="title + '高亮语言'"
        class="code-language-select"
        size="small"
        @change="language = $event"
      >
        <el-option v-for="item in codeLanguageOptions" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
    </header>
    <pre><code class="hljs" v-html="highlighted"></code></pre>
  </section>
</template>

<script lang="ts">
import hljs from "highlight.js/lib/core";
import bash from "highlight.js/lib/languages/bash";
import cpp from "highlight.js/lib/languages/cpp";
import css from "highlight.js/lib/languages/css";
import java from "highlight.js/lib/languages/java";
import javascript from "highlight.js/lib/languages/javascript";
import json from "highlight.js/lib/languages/json";
import python from "highlight.js/lib/languages/python";
import sql from "highlight.js/lib/languages/sql";
import typescript from "highlight.js/lib/languages/typescript";
import xml from "highlight.js/lib/languages/xml";
import "highlight.js/styles/idea.css";

hljs.registerLanguage("bash", bash);
hljs.registerLanguage("cpp", cpp);
hljs.registerLanguage("css", css);
hljs.registerLanguage("java", java);
hljs.registerLanguage("javascript", javascript);
hljs.registerLanguage("json", json);
hljs.registerLanguage("python", python);
hljs.registerLanguage("sql", sql);
hljs.registerLanguage("typescript", typescript);
hljs.registerLanguage("xml", xml);

const codeLanguageOptions = [
  { label: "自动", value: "auto" },
  { label: "Java", value: "java" },
  { label: "JavaScript", value: "javascript" },
  { label: "TypeScript", value: "typescript" },
  { label: "SQL", value: "sql" },
  { label: "Python", value: "python" },
  { label: "C++", value: "cpp" },
  { label: "XML", value: "xml" },
  { label: "JSON", value: "json" },
  { label: "CSS", value: "css" },
  { label: "Shell", value: "bash" },
  { label: "纯文本", value: "plaintext" }
];

const escapeHtml = (value: string) =>
  value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");

const detectCodeLanguage = (filePath: string | null | undefined) => {
  const normalized = (filePath || "").toLowerCase();
  if (/\.(java)$/.test(normalized)) {
    return "java";
  }
  if (/\.(js|jsx|mjs|cjs)$/.test(normalized)) {
    return "javascript";
  }
  if (/\.(ts|tsx)$/.test(normalized)) {
    return "typescript";
  }
  if (/\.(sql)$/.test(normalized)) {
    return "sql";
  }
  if (/\.(py)$/.test(normalized)) {
    return "python";
  }
  if (/\.(cpp|cc|cxx|c\+\+|hpp|hh|hxx|h)$/.test(normalized)) {
    return "cpp";
  }
  if (/\.(xml|html|vue)$/.test(normalized)) {
    return "xml";
  }
  if (/\.(json)$/.test(normalized)) {
    return "json";
  }
  if (/\.(css|scss|less)$/.test(normalized)) {
    return "css";
  }
  if (/\.(sh|bash|zsh|bat|cmd|ps1)$/.test(normalized)) {
    return "bash";
  }
  return "auto";
};

const highlightCode = (value: string | null | undefined, language: string) => {
  if (!value) {
    return "";
  }
  if (language && language !== "auto" && language !== "plaintext" && hljs.getLanguage(language)) {
    return hljs.highlight(value, { language, ignoreIllegals: true }).value;
  }
  if (language === "auto") {
    return hljs.highlightAuto(value).value;
  }
  return escapeHtml(value);
};
</script>

<script setup lang="ts">
import { computed } from "vue";

const props = defineProps<{ code: string; filePath?: string | null; kind: "current" | "suggested" }>();
const language = defineModel<string>("language", { default: "" });
const title = computed(() => props.kind === "current" ? "当前代码" : "建议修改");
const resolvedLanguage = computed(() => language.value || detectCodeLanguage(props.filePath));
const highlighted = computed(() => highlightCode(props.code, resolvedLanguage.value));
</script>

<style scoped>
.code-pane {
  min-width: 0;
  max-width: 100%;
  margin-top: 10px;
  overflow: hidden;
  border: 1px solid #dfe5ef;
  border-radius: 8px;
  background: #f9fafc;
}

.code-pane header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  min-height: 28px;
  padding: 0 12px;
  border-bottom: 1px solid #dfe5ef;
  background: #f2f5f9;
  color: #5f6b7a;
  font-size: 11px;
  font-weight: 800;
}

.code-language-select {
  width: 118px;
  max-width: 100%;
  flex: 0 1 118px;
}

.code-language-select :deep(.el-select__wrapper) {
  min-height: 24px;
  border-radius: 6px;
  background: rgba(255, 255, 255, 0.78);
  box-shadow: 0 0 0 1px rgba(190, 199, 214, 0.78) inset;
}

.code-pane--suggested header {
  background: #eef8f1;
  color: #237a3b;
}

.code-pane--current {
  margin-bottom: 14px;
}

.code-pane pre {
  width: 100%;
  min-width: 0;
  max-width: 100%;
  box-sizing: border-box;
  margin: 0;
  max-height: 260px;
  overflow: auto;
  background: #ffffff;
  font-family: Consolas, "Courier New", monospace;
  font-size: 12px;
  line-height: 1.7;
  tab-size: 2;
  white-space: pre;
}

.code-pane .hljs {
  display: block;
  width: max-content;
  min-width: 100%;
  box-sizing: border-box;
  padding: 12px 14px;
  background: #ffffff;
  color: #1f2328;
  font-family: Consolas, "Courier New", monospace;
  font-size: 12px;
  line-height: 1.7;
}
</style>
