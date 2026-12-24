import assert from "node:assert/strict";
import test from "node:test";
import { createServer } from "vite";

const vite = await createServer({
  configFile: false,
  server: { middlewareMode: true, hmr: false, ws: false, watch: null },
  optimizeDeps: { noDiscovery: true }
});
const { createProjectDrawer, projectFormValues } =
  await vite.ssrLoadModule("/src/views/projects/projectDrawer.ts").finally(() => vite.close());

test("a fresh project form never inherits another project's credentials, owner or branch selections", () => {
  const edit = projectFormValues({
    id: 42, ownerUserId: 2, reviewBranches: "main,Main", excludedReviewBranches: "dev",
    aiReviewEnabled: false, active: false, gitlabWebhookToken: "hidden",
    repositoryWebhookSecret: "hidden", wecomWebhookUrl: "hidden"
  }, [1, 1]);
  assert.deepEqual(edit.memberUserIds, [1, 2]);
  assert.deepEqual(edit.reviewBranches, ["main", "Main"]);
  assert.deepEqual(edit.excludedReviewBranches, ["dev"]);
  assert.equal(edit.aiReviewEnabled, false);
  assert.equal(edit.active, false);
  assert.equal("repositoryWebhookSecret" in edit, false);
  for (const key of ["gitlabWebhookToken", "wecomWebhookUrl"]) {
    assert.equal(edit[key], "");
  }
  Object.assign(edit, projectFormValues());
  assert.equal(edit.id, undefined);
  assert.equal(edit.ownerUserId, null);
  assert.deepEqual(edit.memberUserIds, []);
  assert.deepEqual(edit.reviewBranches, []);
  assert.deepEqual(edit.excludedReviewBranches, []);
  assert.equal(edit.aiReviewEnabled, true);
  assert.equal(edit.active, true);
});

test("late details and branches cannot change the save target of another project in the same repo", async () => {
  const drawer = createProjectDrawer();
  const first = drawer.open(1);
  const branches = first.startBranches();
  let name;
  const late = Promise.resolve({ id: 1, name: "A" }).then(detail => {
    if (first.isCurrent()) name = detail.name;
  });
  drawer.close();
  const second = drawer.open(2);
  name = "B";
  await late;
  assert.equal(name, "B");
  assert.equal(branches(), false);
  assert.equal(drawer.current().projectId, 2);
  assert.equal(second.isCurrent(), true);
  drawer.close();
  assert.equal(second.isCurrent(), false);
  assert.equal(drawer.current(), undefined);
});

test("reopen, credential changes and repeated branch refresh invalidate stale responses", () => {
  const drawer = createProjectDrawer();
  const old = drawer.open(1);
  const current = drawer.open(1);
  assert.equal(old.isCurrent(), false);
  const first = current.startBranches();
  const second = current.startBranches();
  const connection = current.startTest();
  assert.equal(first(), false);
  assert.equal(second(), true);
  current.invalidateGitLab();
  assert.equal(connection(), false);
  assert.equal(second(), false);
  assert.equal(current.isCurrent(), true);
  drawer.open();
  assert.equal(current.isCurrent(), false);
  assert.equal(drawer.current().projectId, undefined);
});
