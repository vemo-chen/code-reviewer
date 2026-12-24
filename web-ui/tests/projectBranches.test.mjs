import assert from "node:assert/strict";
import test from "node:test";
import { createServer } from "vite";

// Use the project's TypeScript transform on Node 20 as well.
const vite = await createServer({
  configFile: false,
  server: { middlewareMode: true, hmr: false, ws: false, watch: null },
  optimizeDeps: { noDiscovery: true }
});
const { isSupportedBranch, parseBranches, serializeBranches } =
  await vite.ssrLoadModule("/src/views/projects/projectBranches.ts").finally(() => vite.close());

test("a branch option or typed tag cannot silently become multiple branches", () => {
  for (const name of ["fix；issue", "a,b", "a，b", "a;b", "a b", "a\tb", "*", "feature/?", "[a]", ""]) {
    assert.equal(isSupportedBranch(name), false, name);
    assert.throws(() => serializeBranches(["main", name]), /分支/);
  }
});

test("existing list syntax, empty scopes and case-sensitive branches round-trip", () => {
  const names = parseBranches("main，Main；release/一 dev;main");
  assert.deepEqual(names, ["main", "Main", "release/一", "dev"]);
  assert.equal(serializeBranches([...names, "main"]), "main,Main,release/一,dev");
  assert.equal(serializeBranches([]), "");
  assert.deepEqual(parseBranches(null), []);
});
