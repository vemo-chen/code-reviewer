import assert from "node:assert/strict";
import test from "node:test";
import { createSSRApp, h } from "vue";
import { renderToString } from "vue/server-renderer";
import { createServer } from "vite";

const vite = await createServer({
  server: { middlewareMode: true, hmr: false, ws: false, watch: null },
  optimizeDeps: { noDiscovery: true }
});
const [{ default: ReviewReport }, { default: ShadowIssue }] = await Promise.all([
  vite.ssrLoadModule("/src/views/reviews/ReviewReport.vue"),
  vite.ssrLoadModule("/src/views/shadow/ShadowIssue.vue")
]).finally(() => vite.close());

async function render(component, props) {
  const app = createSSRApp({ render: () => h(component, props) });
  app.component("ElSelect", () => h("select"));
  app.component("ElOption", () => h("option"));
  app.component("ElEmpty", ({ description }) => h("div", description));
  // Parent components add their scoped CSS attribute to child roots.
  return (await renderToString(app)).replace(/ data-v-[a-f0-9]+/g, "");
}

const comment = {
  filePath: "A.java", lineNo: 81, severity: "MEDIUM", category: "空值处理",
  message: "未检查输入", currentCode: 'log("<script>");', suggestion: "提前返回", suggestedCode: "if (v == null) return;"
};
const original = {
  status: "SUCCESS", riskLevel: "MEDIUM", finalScore: 0, suggestedScore: 87, deductionScore: 13,
  summary: "正式结论", scoreReason: "正式评分理由", comments: [comment]
};

test("both columns render the entire formal report in source order without matching issues", async () => {
  const shadow = {
    ...original, summary: "影子结论", advice: "补充回归测试", finalScore: 92,
    comments: [{ ...comment, message: "第二种风险" }, comment]
  };
  const html = await render(ShadowIssue, { data: { status: "SUCCESS", original, shadow } });
  const left = await render(ReviewReport, { report: original });
  const right = await render(ReviewReport, { report: shadow });
  assert.ok(html.includes(left) && html.includes(right) && html.indexOf(left) < html.indexOf(right));
  assert.match(html, /正式 V1[\s\S]*1 项问题[\s\S]*影子 V2[\s\S]*2 项问题/);
  assert.match(left, />0<\/strong>.*正式结论.*87.*13.*正式评分理由.*问题列表.*A.java:81.*当前代码.*提前返回.*建议修改/s);
  assert.match(right, /总体建议.*补充回归测试/s);
  assert.doesNotMatch(await render(ReviewReport, { report: { ...original, advice: comment.suggestion } }), /总体建议/);
  assert.ok(right.indexOf("第二种风险") < right.indexOf("未检查输入"));
  assert.equal((html.match(/class="comment-card"/g) || []).length, 3);
  assert.match(html, /&lt;script&gt;/);
  assert.doesNotMatch(html, /<script>|仅 V1|仅 V2|共同|待确认|问题分组/);
});

test("zero issues, incomplete history, pending and unavailable reports stay distinct", async () => {
  const compare = data => render(ShadowIssue, { data: { status: "SUCCESS", original, shadow: null, ...data } });
  const empty = await compare({ shadow: { ...original, comments: [] } });
  assert.match(empty, /0 项问题.*暂无问题明细/s);
  const pending = await compare({ status: "RUNNING" });
  assert.match(pending, /正式结论.*影子审查执行中/s);
  assert.doesNotMatch(pending, /0 项问题|暂无问题明细/);
  const failed = await compare({ status: "FAILED", errorMessage: "影子审查执行失败" });
  assert.match(failed, /正式结论.*影子审查执行失败/s);
  const broken = await compare({ original: null, shadow: original });
  assert.match(broken, /正式 V1 审查快照不可用.*影子 V2.*A.java:81/s);
  const history = await compare({ shadow: { ...original, comments: [{ lineNo: 10, message: "旧记录" }] } });
  assert.match(history, /旧记录.*暂无建议/s);
  assert.equal((history.match(/class="code-pane code-pane--current"/g) || []).length, 1);
});
