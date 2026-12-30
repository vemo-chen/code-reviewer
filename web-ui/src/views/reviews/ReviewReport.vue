<template>
  <div class="review-report">
    <section class="detail-section detail-section--compliance">
      <div class="compliance-head">
        <div class="compliance-head__main">
          <h5>合规性评估</h5>
          <div class="detail-meta">
            <ReviewStatePill kind="task" :value="report.status" />
            <ReviewStatePill kind="risk" :value="report.riskLevel" />
          </div>
        </div>
        <div class="compliance-score">
          <span class="compliance-score__label">得分</span>
          <strong>{{ report.finalScore ?? "--" }}</strong>
        </div>
      </div>

      <div class="compliance-highlight">
        <div class="compliance-highlight__title">评估摘要</div>
        <p>{{ report.summary || report.briefSummary || "暂无摘要" }}</p>
        <p v-if="overallAdvice"><strong>总体建议：</strong>{{ overallAdvice }}</p>
      </div>

      <div class="compliance-deductions">
        <div class="deduction-chip">
          <span>建议评分</span>
          <strong>{{ report.suggestedScore ?? "--" }}</strong>
        </div>
        <div class="deduction-chip">
          <span>扣分</span>
          <strong>{{ report.deductionScore ?? "--" }}</strong>
        </div>
      </div>

      <div v-if="report.scoreReason" class="score-note">
        <p class="score-note__text">{{ report.scoreReason }}</p>
      </div>
    </section>

    <section v-if="report.status === 'FAILED'" class="detail-section detail-section--failure">
      <slot name="failure" />
    </section>
    <section v-else class="detail-section">
      <h5 class="section-title">问题列表</h5>
      <div v-if="report.comments.length" class="comment-list">
        <article v-for="(comment, index) in report.comments" :key="commentKey(comment, index)" class="comment-card">
          <div class="comment-head">
            <strong>{{ comment.category || "代码问题" }}</strong>
            <ReviewStatePill kind="risk" :value="comment.severity" />
          </div>
          <p class="comment-location">{{ comment.filePath || "--" }}:{{ comment.lineNo || "--" }}</p>
          <p class="comment-body"><strong>问题：</strong>{{ comment.message }}</p>
          <ReviewCodePane
            v-if="comment.currentCode"
            kind="current"
            :code="comment.currentCode"
            :file-path="comment.filePath"
            :language="languages[commentKey(comment, index)]"
            @update:language="setLanguage(comment, index, $event)"
          />
          <p class="suggestion"><strong>建议：</strong>{{ comment.suggestion || "暂无建议" }}</p>
          <ReviewCodePane
            v-if="comment.suggestedCode"
            kind="suggested"
            :code="comment.suggestedCode"
            :file-path="comment.filePath"
            :language="languages[commentKey(comment, index)]"
            @update:language="setLanguage(comment, index, $event)"
          />
        </article>
      </div>
      <el-empty v-else description="暂无问题明细" />
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed } from "vue";
import ReviewCodePane from "./ReviewCodePane.vue";
import ReviewStatePill from "./ReviewStatePill.vue";
import type { ReviewReportComment, ReviewReportData } from "../../api/reviewReport";

const props = defineProps<{ report: ReviewReportData }>();
const languages = defineModel<Record<string, string>>("languages", { default: () => ({}) });

const overallAdvice = computed(() => {
  const { advice, comments } = props.report;
  if (!advice) return null;
  // A verified batch can already contain all individual recommendations as its overall advice.
  const recommendations = comments.map(item => item.suggestion).filter(Boolean).join("\n");
  return advice.trim() === recommendations.trim() ? null : advice;
});

function commentKey(comment: ReviewReportComment, index: number) {
  return comment.id == null ? "index:" + index : "id:" + comment.id;
}

function setLanguage(comment: ReviewReportComment, index: number, language: string) {
  languages.value = { ...languages.value, [commentKey(comment, index)]: language };
}
</script>

<style scoped>
.review-report {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 14px;
  min-width: 0;
  align-content: start;
  overflow-wrap: anywhere;
  container: review-report / inline-size;
}

.detail-section {
  min-width: 0;
  max-width: 100%;
  overflow-x: hidden;
  border-radius: 10px;
  background: #f8fafc;
  padding: 16px;
  border: 1px solid #ebeef5;
  box-shadow: none;
}

.detail-section--compliance {
  display: grid;
  gap: 14px;
}

.compliance-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
}

.compliance-head__main {
  display: grid;
  gap: 8px;
}

.compliance-head__main h5 {
  margin: 0;
  color: var(--cr-text);
  font-size: 18px;
  font-weight: 800;
}

.section-title {
  margin: 0 0 12px;
  color: var(--cr-text);
  font-size: 18px;
  font-weight: 800;
}

.compliance-score {
  display: grid;
  justify-items: end;
  gap: 4px;
}

.compliance-score__label {
  color: rgba(96, 98, 102, 0.76);
  font-size: 10px;
  font-weight: 800;
  letter-spacing: 0.08em;
  text-transform: uppercase;
}

.compliance-score strong {
  color: var(--cr-primary-deep);
  font-size: 42px;
  line-height: 1;
  font-weight: 900;
}

.compliance-highlight {
  border: 1px solid #ebeef5;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.72);
  padding: 14px;
}

.compliance-highlight__title {
  margin-bottom: 8px;
  color: var(--cr-text);
  font-size: 12px;
  font-weight: 800;
}

.compliance-highlight p {
  margin: 0;
  white-space: pre-line;
  color: var(--cr-text-soft);
  font-size: 12px;
  line-height: 1.7;
}

.compliance-highlight p + p { margin-top: 6px; }

.compliance-deductions {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.deduction-chip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid #ebeef5;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.72);
}

.deduction-chip span {
  color: var(--cr-text-soft);
  font-size: 11px;
}

.deduction-chip strong {
  color: var(--cr-primary-deep);
  font-size: 12px;
  font-weight: 800;
}

.detail-meta {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.score-note {
  display: grid;
  margin-top: -2px;
  padding: 2px 2px 0 12px;
}

.score-note__text {
  margin: 0;
  color: rgba(120, 107, 93, 0.82);
  font-size: 11px;
  line-height: 1.6;
}

.detail-section--failure {
  display: grid;
  gap: 12px;
}

.comment-list {
  display: grid;
  gap: 12px;
  min-width: 0;
  max-width: 100%;
}

.comment-card {
  min-width: 0;
  max-width: 100%;
  overflow: hidden;
  border-radius: 10px;
  background: var(--cr-surface-paper);
  padding: 14px;
}

.comment-card p {
  margin: 0;
  color: var(--cr-text-soft);
  font-size: 12px;
  line-height: 1.7;
}

.comment-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}

.comment-head strong {
  color: var(--cr-text);
}

.comment-location {
  margin: 8px 0;
  font-size: 11px;
  line-height: 1.5;
  color: rgba(120, 107, 93, 0.58);
  word-break: break-all;
}

.comment-body {
  color: var(--cr-text-soft);
}

.comment-body strong,
.suggestion strong {
  color: var(--cr-text);
  font-weight: 800;
}

.suggestion {
  margin-top: 14px;
}

@media (max-width: 960px) {
  .compliance-deductions { grid-template-columns: 1fr; }
  .compliance-head { flex-direction: column; }
  .compliance-score { justify-items: start; }
}

@container review-report (max-width: 360px) {
  .detail-section, .comment-card { padding: 10px; }
  .compliance-deductions { grid-template-columns: 1fr; }
  .compliance-head, .comment-head { flex-wrap: wrap; }
}
</style>
