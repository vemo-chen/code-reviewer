import assert from "node:assert/strict";
import test from "node:test";
import axios from "axios";
import { effectScope } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createServer } from "vite";

const vite = await createServer({
  configFile: false,
  server: { middlewareMode: true, hmr: false, ws: false, watch: null },
  optimizeDeps: { noDiscovery: true }
});
const [
  { useAuthStore }, { useShadowAccess }, { useShadowResource },
  { differenceLabel, duration, number, validRate, result, distribution }, shadowApi, { default: http }
] = await Promise.all([
  "/src/stores/auth.ts", "/src/stores/shadowAccess.ts", "/src/views/shadow/useShadowResource.ts",
  "/src/views/shadow/display.ts", "/src/api/shadow.ts", "/src/api/http.ts"
].map(path => vite.ssrLoadModule(path))).finally(() => vite.close());

const project = { projectId: 7, projectName: "orders", roundNo: 2 };
const response = data => ({ data: { success: true, data } });

function setup(t, role = "USER") {
  const originalWindow = globalThis.window;
  globalThis.window = { localStorage: { getItem: key => key === "code-reviewer-token" ? "fixture" : null } };
  setActivePinia(createPinia());
  t.after(() => {
    setActivePinia(undefined);
    globalThis.window = originalWindow;
  });
  const auth = useAuthStore();
  auth.token = "fixture";
  auth.user = { userId: 9, role };
  return { auth, access: useShadowAccess() };
}

test("optional menu probes fail closed and never trigger logout on normal pages", async t => {
  const { auth, access } = setup(t, "ADMIN");
  let reply = { visible: true, admin: true, projects: [] };
  const probe = t.mock.method(axios, "get", async (url, options) => {
    assert.equal(url, "/api/shadow/access");
    assert.equal(options.headers.Authorization, "Bearer fixture");
    if (!reply) throw new axios.AxiosError("unauthorized", "401");
    return response(reply);
  });
  assert.equal(await access.refresh(), true);
  assert.equal(access.admin, true);
  for (const restricted of [null, {}, { visible: false, admin: false, projects: [] }]) {
    reply = restricted;
    assert.equal(await access.refresh(), false);
    assert.equal(access.admin, false);
    assert.equal(access.visible, false);
    assert.equal(auth.isLoggedIn, true);
  }
  globalThis.window.localStorage.getItem = () => "another-tab";
  assert.equal(await access.refresh(), false);
  auth.user = null;
  assert.equal(await access.refresh(), false);
  assert.equal(probe.mock.callCount(), 4);
});

test("both admin claims must agree and project owner access is tied to the current project and round", async t => {
  const { auth, access } = setup(t, "ADMIN");
  let reply = { visible: true, admin: false, projects: [project] };
  t.mock.method(axios, "get", async () => response(reply));
  assert.equal(await access.refresh(), true);
  assert.equal(access.admin, false);
  const first = access.scope;
  reply = { ...reply, projects: [{ ...project, roundNo: 3 }] };
  await access.refresh();
  assert.notEqual(access.scope, first);
  auth.user = { userId: 12, role: "USER" };
  assert.equal(access.visible, false);
  assert.deepEqual(access.projects, []);
  for (const data of [{ ...reply, admin: true }, { ...reply, projects: [] }]) {
    reply = data;
    assert.equal(await access.refresh(), false);
    assert.equal(access.admin, false);
  }
});

test("a late response cannot restore permissions after revocation or an account switch", async t => {
  const { access, auth } = setup(t);
  let finish;
  t.mock.method(axios, "get", () => new Promise(resolve => {
    finish = () => resolve(response({ visible: true, admin: false, projects: [project] }));
  }));
  for (const revoke of [access.clear, () => { auth.token = "next-session"; }]) {
    const pending = access.refresh();
    revoke();
    finish();
    assert.equal(await pending, false);
    assert.equal(access.visible, false);
  }
});

test("out-of-order and disposed comparison requests cannot put stale data back on screen", async t => {
  setup(t);
  const requests = [];
  const scope = effectScope();
  const list = scope.run(() => useShadowResource(signal => new Promise(resolve => requests.push({ resolve, signal }))));
  const first = list.load();
  const second = list.load();
  assert.equal(requests[0].signal.aborted, true);
  requests[1].resolve(response("new"));
  await second;
  requests[0].resolve(response("old"));
  await first;
  assert.equal(list.data.value, "new");
  const last = list.load();
  assert.equal(list.data.value, undefined);
  scope.stop();
  assert.equal(requests[2].signal.aborted, true);
  requests[2].resolve(response("hidden"));
  await last;
  assert.equal(list.data.value, undefined);
});

test("a server permission denial removes open shadow content", async t => {
  const { access } = setup(t);
  t.mock.method(axios, "get", async () => response({ visible: true, admin: false, projects: [project] }));
  assert.equal(await access.refresh(), true);
  const scope = effectScope();
  const detail = scope.run(() => useShadowResource(async () => {
    throw new axios.AxiosError("forbidden", "403", undefined, undefined, { status: 403 });
  }));
  await detail.load();
  assert.equal(access.visible, false);
  assert.equal(detail.data.value, undefined);
  scope.stop();
});

test("shadow requests use separate endpoints and omit formal project writes", async t => {
  const get = t.mock.method(http, "get", async () => response([]));
  const put = t.mock.method(http, "put", async () => response(null));
  const signal = new AbortController().signal;
  const params = { projectId: 7, startDate: "2026-02-03", endDate: "2026-02-04" };
  await shadowApi.fetchShadowProjects(signal);
  await shadowApi.fetchComparisons({ ...params, pageNo: 1, pageSize: 10, keyword: "fix" }, signal);
  await shadowApi.fetchComparison(8, signal);
  await shadowApi.fetchShadowStats(params, signal);
  await shadowApi.saveShadowProject(7, { enabled: true, sampleRate: 30 });
  assert.deepEqual(get.mock.calls.map(c => c.arguments[0]), [
    "/shadow/projects", "/shadow/comparisons", "/shadow/comparisons/8", "/shadow/stats"
  ]);
  assert.deepEqual(get.mock.calls.at(-1).arguments[1].params, params);
  assert.deepEqual(put.mock.calls[0].arguments, ["/shadow/projects/7", { enabled: true, sampleRate: 30 }]);
});

test("percentages require a nonzero baseline, missing observations are not counted as zero", () => {
  assert.equal(number(null), "—");
  assert.equal(number(0), "0");
  assert.equal(differenceLabel(0, 50), "—");
  assert.equal(differenceLabel(50, null), "—");
  assert.equal(differenceLabel(50, 60), "+20%");
  assert.equal(differenceLabel(40, 10), "-75%");
  assert.equal(duration(null), "—");
  assert.equal(duration(999), "999 ms");
  assert.equal(duration(1250), "1.25 s");
  assert.deepEqual([0, 1, 20, 20.5, 100, 101, null, undefined].filter(validRate), [1, 20, 100]);
});

test("comparison cells distinguish zero values from missing reviews and pending issues", () => {
  assert.equal(result(null, null), "—");
  assert.equal(result(0, null), "0 项");
  assert.equal(result(1, 0), "1 项 / 0 分");
  const row = { status: "SUCCESS", commonCount: 0, originalOnlyCount: 1, shadowOnlyCount: 3 };
  assert.equal(distribution(row), "共同 0 · 仅 V1 1 · 仅 V2 3");
  assert.equal(distribution({ ...row, pendingCount: 2 }), "共同 0 · 仅 V1 1 · 仅 V2 3 · 待确认 2");
  assert.equal(distribution({ ...row, status: "RUNNING" }), "暂无对比");
  assert.equal(distribution({ ...row, errorMessage: "解析失败" }), "解析失败");
});
