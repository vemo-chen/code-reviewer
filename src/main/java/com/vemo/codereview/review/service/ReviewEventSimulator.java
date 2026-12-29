package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Bounded symbolic replay over a supplied snapshot. Never loads classes or evaluates repository code. */
final class ReviewEventSimulator {
    private static final int LIMIT = 4800;
    private static final Pattern CLOCK = Pattern.compile(
        "(?i)stale|newer|older|updatedAt|timestamp|sequence|isBefore|isAfter|accept\\w*Time|supersed");
    private static final Pattern WORK = Pattern.compile("(?i)(create|submit|enqueue|schedule|dispatch|insert)\\w*(task|job|work|command)\\w*");
    private static final Pattern REVOKE = Pattern.compile("(?i)cancel|revoke|withdraw|unschedule|supersede|disable|clearRetry|delete");
    private static final Pattern DISPLAY = Pattern.compile("(?i)get\\w*(title|name|label|description|summary|caption|subject)");
    private static final Pattern SENSITIVE = Pattern.compile("(?i)token|secret|password|credential|apiKey|authorization|privateKey");

    String simulate(Map<String, String> sources, Map<String, Set<Integer>> addedLines) {
        if (sources == null || addedLines == null || addedLines.isEmpty()) return "";
        Index index = new Index(addedLines);
        JavaParser parser = new JavaParser(new ParserConfiguration().setAttributeComments(false)
            .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
        Set<String> sorted = new TreeSet<>();
        for (String path : sources.keySet()) {
            if (path != null && path.length() <= 320 && path.matches("[\\p{L}\\d_@./ -]+\\.java")
                && !path.contains("..") && !SENSITIVE.matcher(path).find()) sorted.add(path);
        }
        int count = 0;
        for (String path : sorted) {
            if (++count > 12) break;
            String text = sources.get(path);
            if (text == null || text.length() > 300000) continue;
            try {
                ParseResult<CompilationUnit> result = parser.parse(text);
                if (result.isSuccessful()) result.getResult().ifPresent(unit -> index.add(path, unit));
            } catch (RuntimeException | StackOverflowError malformed) {
                // Context is optional. A failed parse cannot establish a path.
            }
        }
        if (index.methods.size() > 1500 || index.calls.size() > 5000) return "";
        for (MethodDeclaration method : index.methods) {
            if (index.out.length() >= LIMIT - 150) break;
            try {
                inspect(index, method);
            } catch (RuntimeException | StackOverflowError unsupported) {
                // Unsupported source cannot invalidate unrelated replay candidates.
            }
        }
        return index.out.toString();
    }

    private void inspect(Index index, MethodDeclaration method) {
        for (VariableDeclarator flag : method.findAll(VariableDeclarator.class)) {
            if (!flag.getInitializer().isPresent()) continue;
            Expression init = flag.getInitializer().get();
            // A comparison between two versions of the same attribute is the join point.
            MethodCallExpr equal = call(init, "equals");
            if (equal == null || !equal.getParentNode().filter(n -> n instanceof UnaryExpr
                && ((UnaryExpr) n).getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT).isPresent()) continue;
            List<MethodCallExpr> reads = equal.findAll(MethodCallExpr.class, c -> c.getNameAsString()
                .matches("(?i)get\\w*(sha|version|revision|head|hash|etag|generation|commit)"));
            if (reads.size() != 2 || !reads.get(0).getName().equals(reads.get(1).getName())) continue;
            String version = reads.get(0).getNameAsString().substring(3);
            List<IfStmt> guards = method.findAll(IfStmt.class);
            IfStmt missing = null, empty = null, same = null;
            for (IfStmt test : guards) {
                Expression predicate = test.getCondition();
                if (nullTest(predicate)) {
                    if (line(test) < line(flag)) missing = test;
                    else if (empty == null) empty = test;
                }
                if (predicate.toString().equals("!" + flag.getNameAsString())) same = test;
            }
            if (same == null || line(same) < line(flag)) continue;
            if (guards.stream().anyMatch(g -> CLOCK.matcher(g.getCondition().toString()).find())) continue;
            Replay replay = new Replay(index, method, missing, empty, same, flag, version);
            replay.delayed();
            if (missing != null && empty != null && line(same) >= line(empty) && replay.canCreate()) {
                for (MethodCallExpr invocation : index.calls.getOrDefault(method.getNameAsString(), Collections.emptyList())) {
                    if (index.resolve(invocation) == method) replay.filter(invocation);
                }
            }
        }
    }

    private static boolean nullTest(Expression expr) {
        return expr.isBinaryExpr() && expr.asBinaryExpr().getOperator() == BinaryExpr.Operator.EQUALS
            && (expr.asBinaryExpr().getLeft().isNullLiteralExpr() || expr.asBinaryExpr().getRight().isNullLiteralExpr());
    }

    private enum Job { NONE, PENDING, RETRY, CANCELED }
    private static final class History {
        String storedVersion;
        Job job = Job.NONE;
        String value;
    }

    private static final class Replay {
        final Index index;
        final MethodDeclaration handler;
        final IfStmt missing, empty, same;
        final VariableDeclarator flag;
        final String version;

        Replay(Index index, MethodDeclaration handler, IfStmt missing, IfStmt empty, IfStmt same,
               VariableDeclarator flag, String version) {
            this.index = index;
            this.handler = handler;
            this.missing = missing;
            this.empty = empty;
            this.same = same;
            this.flag = flag;
            this.version = version;
        }

        boolean canCreate() {
            return work(missing.getThenStmt(), 0) != null && exits(missing) && exits(empty);
        }

        String lookupEvidence() {
            MethodCallExpr key = handler.findFirst(MethodCallExpr.class, c -> line(c) <= line(flag)
                && c.getNameAsString().matches("get\\w*(Key|Identity)")).orElse(null);
            return key == null ? "查询键不确定" : key.getNameAsString() + "@" + index.ref(key);
        }

        MethodCallExpr work(Node node, int depth) {
            for (MethodCallExpr c : node.findAll(MethodCallExpr.class)) {
                if (WORK.matcher(c.getNameAsString()).matches()) return c;
                MethodDeclaration target = depth < 2 ? index.resolve(c) : null;
                if (target != null && c.getNameAsString().matches("(?i)create\\w*|register\\w*|start\\w*")) {
                    MethodCallExpr action = work(target, depth + 1);
                    if (action != null) return action;
                }
            }
            return null;
        }

        void filter(MethodCallExpr invocation) {
            Statement next = parent(invocation, Statement.class);
            if (next == null || !(next.getParentNode().orElse(null) instanceof BlockStmt)) return;
            BlockStmt block = (BlockStmt) next.getParentNode().get();
            for (Statement stmt : block.getStatements()) {
                if (stmt == next) break;
                if (!stmt.isIfStmt()) continue;
                IfStmt guard = stmt.asIfStmt();
                if (!exits(guard)) continue;
                for (MethodCallExpr predicate : guard.getCondition().findAll(MethodCallExpr.class)) {
                    if (!predicate.getNameAsString().matches("(?i)(is|can|should)?(allowed|eligible|accept|matches|permit|include|exclude|enabled)\\w*")) continue;
                    if (!index.changed(predicate) && !index.changed(index.resolve(predicate))) continue;
                    MethodCallExpr input = null;
                    for (MethodCallExpr arg : predicate.findAll(MethodCallExpr.class)) {
                        if (arg.getNameAsString().startsWith("get") && arg.getArguments().isEmpty()) input = arg;
                    }
                    if (input == null || !input.getScope().isPresent()
                        || !invocation.getArguments().contains(input.getScope().get())) continue;
                    for (MethodCallExpr rejected : guard.getThenStmt().findAll(MethodCallExpr.class)) {
                        MethodDeclaration reject = index.resolve(rejected);
                        if (reject == null || !rejected.getArguments().contains(input.getScope().get())) continue;
                        simulateGate(block, predicate, input, reject, invocation);
                    }
                }
            }
        }

        void simulateGate(BlockStmt block, MethodCallExpr predicate, MethodCallExpr input,
                          MethodDeclaration reject, MethodCallExpr accepted) {
            MethodCallExpr insert = call(reject, "insert");
            CatchClause duplicate = reject.findFirst(CatchClause.class, c -> c.getParameter().getTypeAsString()
                .matches(".*(Duplicate|Unique|Conflict).*") && c.getBody().findFirst(ReturnStmt.class).isPresent()).orElse(null);
            if (insert == null || duplicate == null || work(reject, 0) != null) return;
            boolean cancel = reject.findAll(MethodCallExpr.class).stream()
                .anyMatch(c -> REVOKE.matcher(c.getNameAsString()).find());
            String field = input.getNameAsString().substring(3);
            String key = index.key(block, field, version);
            if (key == null) return; // The changed selector participates in identity.
            MethodCallExpr store = index.deepCall(reject, "set" + version);
            MethodDeclaration policy = index.resolve(predicate);
            MethodCallExpr create = work(missing.getThenStmt(), 0);
            String policyEvidence = "";
            if (policy != null) {
                MethodCallExpr exclusions = policy.findFirst(MethodCallExpr.class,
                    c -> c.getNameAsString().matches("(?i)get\\w*(excluded|denied|blocked)\\w*")).orElse(null);
                policyEvidence = exclusions == null ? " 策略@" + index.ref(policy)
                    : " 固定 " + exclusions.getNameAsString() + "={A}，允许列表空@" + index.ref(exclusions);
            }
            String evidence = "变更门 " + predicate.getNameAsString() + "(" + field + ")@" + index.ref(predicate)
                + policyEvidence + "，" + key + "，拒绝分支 insert@" + index.ref(insert)
                + (store == null ? "（不确定是否保存版本）" : "，set" + version + "@" + index.ref(store))
                + "，冲突返回@" + index.ref(duplicate) + "，通过→" + accepted.getNameAsString() + "@" + index.ref(accepted)
                + "，查找 " + lookupEvidence() + "，记录缺失判断@" + index.ref(missing)
                + "，新记录→" + create.getNameAsString() + "@" + index.ref(create)
                + "，复用判断@" + index.ref(flag) + "，无任务分支@" + index.ref(empty);
            History blocked = new History();
            String first = deliver(blocked, "v1", false, cancel);
            String second = deliver(blocked, "v1", true, cancel);
            StringBuilder rows = new StringBuilder();
            if (blocked.job == Job.NONE && second != null) {
                rows.append("\nA→B | 初始无记录、无任务 | ①拒绝 ").append(first)
                    .append(" | ②允许 ").append(second).append(" | 终态无任务，核实首次获得资格时是否漏建");
            }
            MethodDeclaration polling = index.polling();
            for (Job phase : new Job[]{Job.PENDING, Job.RETRY}) {
                if (phase == Job.RETRY && polling == null) continue;
                History active = new History();
                String begin = deliver(active, "v1", true, cancel);
                if (active.job != Job.PENDING) continue;
                if (phase == Job.RETRY) active.job = Job.RETRY;
                String end = deliver(active, "v1", false, cancel);
                if (active.job == phase) {
                    rows.append("\nB→A | 初始无记录 | ①允许 ").append(begin)
                        .append(phase == Job.RETRY ? "，假定执行失败已安排重试" : "，尚未执行")
                        .append(" | ②拒绝 ").append(end).append(" | 旧任务仍为 ").append(active.job)
                        .append(polling == null ? "，后续调度不确定" : "，核实到期轮询@" + index.ref(polling))
                        .append(" 及执行前是否另行撤销/拦截副作用");
                }
            }
            if (rows.length() > 0 && polling != null) {
                rows.append("\n轮询候选 ").append(polling.getNameAsString()).append("@").append(index.ref(polling))
                    .append(" 查询包含 PENDING、FAILED 和重试条件，未证明一定执行。");
                for (MethodCallExpr call : index.calls.getOrDefault(polling.getNameAsString(), Collections.emptyList())) {
                    if (index.resolve(call) == polling) {
                        rows.append(" 调用点@").append(index.ref(call));
                        break;
                    }
                }
            }
            if (rows.length() > 0) index.emit("固定业务键 K、" + version + "=v1，只改变 " + field + "（A 拒绝，B 允许）。"
                + evidence + rows);
        }

        String deliver(History state, String incomingVersion, boolean allowed, boolean cancel) {
            boolean exists = state.storedVersion != null;
            boolean changed = !incomingVersion.equals(state.storedVersion);
            if (!allowed) {
                if (!exists) state.storedVersion = incomingVersion;
                if (exists && cancel) state.job = Job.CANCELED;
                return exists ? "同键插入冲突→返回" : "保存 K/v1，未建任务";
            }
            state.storedVersion = incomingVersion;
            if (!exists) {
                state.job = Job.PENDING;
                return "新建任务";
            }
            if (state.job == Job.NONE) {
                MethodCallExpr create = work(empty.getThenStmt(), 0);
                if (create == null) return null;
                IfStmt condition = parent(create, IfStmt.class);
                if (condition == empty) state.job = Job.PENDING;
                else if (condition == null || !condition.getCondition().toString().equals(flag.getNameAsString())
                    || condition.getElseStmt().isPresent() || !condition.getThenStmt().isAncestorOf(create)) return null;
                else if (changed) state.job = Job.PENDING;
                return flag.getNameAsString() + "=" + changed + (state.job == Job.NONE ? "，跳过 " : "，执行 ") + create.getNameAsString() + "@" + index.ref(create) + " 后返回";
            }
            return null;
        }

        void delayed() {
            for (MethodCallExpr invocation : same.getThenStmt().findAll(MethodCallExpr.class)) {
                MethodDeclaration update = index.resolve(invocation);
                if (update == null || (!index.changed(invocation) && !index.changed(update))) continue;
                if (update.findAll(IfStmt.class).stream().anyMatch(g -> CLOCK.matcher(g.getCondition().toString()).find())) continue;
                MethodCallExpr persist = update.findFirst(MethodCallExpr.class,
                    c -> c.getNameAsString().matches("update|updateById|save|persist")).orElse(null);
                if (persist == null) continue;
                for (MethodCallExpr write : update.findAll(MethodCallExpr.class)) {
                    if (!write.getNameAsString().equals("set") || write.getArguments().size() != 2) continue;
                    Expression rhs = write.getArgument(1);
                    if (!rhs.isMethodCallExpr() || !DISPLAY.matcher(rhs.asMethodCallExpr().getNameAsString()).matches()) continue;
                    String getter = rhs.asMethodCallExpr().getNameAsString();
                    MethodCallExpr compare = update.findFirst(MethodCallExpr.class, c -> c.getNameAsString().equals("equals")
                        && c.findAll(MethodCallExpr.class, r -> r.getNameAsString().equals(getter)).size() == 2).orElse(null);
                    if (compare == null || line(compare) > line(write) || line(persist) < line(write)) continue;
                    if (SENSITIVE.matcher(getter).find()) continue;
                    History history = new History();
                    history.storedVersion = "v1";
                    history.value = "V0";
                    String newest = applyValue(history, "v1", "V2");
                    String late = applyValue(history, "v1", "V1");
                    index.emit("固定业务键 K（" + lookupEvidence() + "，假设查询命中同一对象和任务）、" + version + "=v1。"
                        + "版本比较@" + index.ref(flag) + "，" + flag.getNameAsString() + "=false→"
                        + invocation.getNameAsString() + "@" + index.ref(invocation) + "，" + getter
                        + " 比较@" + index.ref(compare) + "→set@" + index.ref(write) + "→" + persist.getNameAsString() + "@" + index.ref(persist)
                        + "\n乱序回放 | 初始 " + getter.substring(3) + "=V0 | ①较新 t2（例如合并终态）" + newest
                        + " | ②迟到 t1≤t2（旧更新）" + late + " | 最终 " + getter.substring(3) + "=" + history.value
                        + "。仅模拟值不同、其余守卫放行，未证实入口有无时间或终态保护。");
                    break;
                }
            }
        }

        String applyValue(History history, String incomingVersion, String input) {
            String before = history.value;
            if (incomingVersion.equals(history.storedVersion) && !input.equals(before)) history.value = input;
            return before + "→" + history.value;
        }
    }

    private static final class Index {
        final Map<String, Set<Integer>> added;
        final List<MethodDeclaration> methods = new ArrayList<>();
        final Map<String, List<MethodCallExpr>> calls = new HashMap<>();
        final Map<CompilationUnit, String> paths = new java.util.IdentityHashMap<>();
        final Map<CompilationUnit, Map<String, String>> receivers = new java.util.IdentityHashMap<>();
        final StringBuilder out = new StringBuilder();

        Index(Map<String, Set<Integer>> added) { this.added = added; }

        void add(String path, CompilationUnit unit) {
            paths.put(unit, path);
            Map<String, String> types = new HashMap<>();
            for (FieldDeclaration field : unit.findAll(FieldDeclaration.class)) {
                for (VariableDeclarator v : field.getVariables()) {
                    if (v.getType().isClassOrInterfaceType()) {
                        types.put(v.getNameAsString(), v.getType().asClassOrInterfaceType().getNameAsString());
                    }
                }
            }
            receivers.put(unit, types);
            methods.addAll(unit.findAll(MethodDeclaration.class));
            for (MethodCallExpr c : unit.findAll(MethodCallExpr.class)) {
                calls.computeIfAbsent(c.getNameAsString(), k -> new ArrayList<>()).add(c);
            }
        }

        MethodDeclaration resolve(MethodCallExpr call) {
            MethodDeclaration candidate = null;
            CompilationUnit source = call.findCompilationUnit().get();
            String receiver = call.getScope().map(Node::toString).orElse("");
            String owner = receivers.get(source).get(receiver);
            for (MethodDeclaration m : methods) {
                if (!m.getNameAsString().equals(call.getNameAsString()) || m.getParameters().size() != call.getArguments().size()) continue;
                CompilationUnit target = m.findCompilationUnit().get();
                if (owner != null && target.getTypes().stream().noneMatch(t -> t.getNameAsString().equals(owner))) continue;
                if ((receiver.isEmpty() || receiver.equals("this")) && target != source) continue;
                if (candidate != null) return null;
                candidate = m;
            }
            return candidate;
        }

        MethodCallExpr deepCall(MethodDeclaration owner, String name) {
            MethodCallExpr found = call(owner, name);
            if (found != null) return found;
            for (MethodCallExpr c : owner.findAll(MethodCallExpr.class)) {
                MethodDeclaration target = resolve(c);
                if (target == null) continue;
                found = call(target, name);
                if (found != null) return found;
            }
            return null;
        }

        String key(BlockStmt block, String field, String version) {
            for (VariableDeclarator v : block.findAll(VariableDeclarator.class)) {
                if (!v.getInitializer().isPresent() || !v.getInitializer().get().isMethodCallExpr()) continue;
                MethodDeclaration normalize = resolve(v.getInitializer().get().asMethodCallExpr());
                if (normalize == null) continue;
                MethodCallExpr setter = call(normalize, "set" + field);
                if (setter == null) continue;
                Set<String> filter = getters(setter);
                filter.add("get" + field);
                for (MethodCallExpr bind : normalize.findAll(MethodCallExpr.class)) {
                    if (!bind.getNameAsString().matches("set\\w*(Key|Identity)") || bind.getArguments().size() != 1
                        || !bind.getArgument(0).isMethodCallExpr()) continue;
                    MethodDeclaration build = resolve(bind.getArgument(0).asMethodCallExpr());
                    if (build == null) continue;
                    Set<String> keys = getters(build);
                    if (keys.contains("get" + field)) return null;
                    for (String key : keys) {
                        if (filter.contains(key) && !key.equals("getId") && key.matches("get.*(Branch|Route|Scope|Channel|Region|Group|Category|Type|Zone)")) return null;
                    }
                    if (!keys.isEmpty()) return "键@" + ref(build) + " " + keys + "，" + field + "取值" + getters(setter) + "@" + ref(setter)
                        + "，未见该筛选值入键";
                }
            }
            return "键构造不确定，假设两次命中同键且保留 " + version;
        }

        MethodDeclaration polling() {
            for (MethodDeclaration m : methods) {
                String body = m.toString();
                if (body.contains("PENDING") && body.contains("FAILED") && body.toLowerCase(java.util.Locale.ROOT).contains("retry")
                    && call(m, "selectList") != null) return m;
            }
            return null;
        }

        String ref(Node n) {
            String path = paths.get(n.findCompilationUnit().get());
            return path.substring(path.lastIndexOf('/') + 1) + ":" + line(n instanceof MethodCallExpr
                ? ((MethodCallExpr) n).getName() : n);
        }

        boolean changed(Node n) {
            if (n == null) return false;
            String path = paths.get(n.findCompilationUnit().get());
            Set<Integer> lines = added.get(path);
            if (lines == null) return false;
            int end = n.getEnd().get().line;
            for (int i = line(n); i <= end; i++) if (lines.contains(i)) return true;
            return false;
        }

        void emit(String section) {
            String heading = out.length() == 0 ? "多事件反例候选（静态路径模拟，未证实，不可直接作为结论）。假设其他校验通过、同键唯一、事务成功，行号取自 HEAD。\n" : "\n";
            if (!SENSITIVE.matcher(section).find() && out.length() + section.length() + heading.length() <= LIMIT) {
                out.append(heading).append(section);
            }
        }
    }

    private static <T extends Node> T parent(Node child, Class<T> type) {
        Node current = child.getParentNode().orElse(null);
        while (current != null && !type.isInstance(current)) current = current.getParentNode().orElse(null);
        return type.cast(current);
    }

    private static boolean exits(IfStmt stmt) {
        return stmt.getThenStmt().findFirst(ReturnStmt.class).isPresent();
    }

    private static MethodCallExpr call(Node node, String name) {
        return node.findFirst(MethodCallExpr.class, c -> c.getNameAsString().equals(name)).orElse(null);
    }

    private static Set<String> getters(Node node) {
        Set<String> result = new LinkedHashSet<>();
        for (MethodCallExpr c : node.findAll(MethodCallExpr.class)) {
            if (c.getNameAsString().startsWith("get") && c.getArguments().isEmpty()) result.add(c.getNameAsString());
        }
        return result;
    }

    private static int line(Node node) {
        return node.getBegin().get().line;
    }
}
