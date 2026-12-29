package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** A bounded reverse walk over the files already authorized and read for a single query. */
final class ReviewJavaCallerTrace {
    private final Map<String, String> sources;
    private final JavaParser parser = new JavaParser(new ParserConfiguration().setAttributeComments(false));
    private final Map<String, CompilationUnit> units = new HashMap<>();
    private final Set<String> visited = new HashSet<>();
    private final List<Hit> results = new ArrayList<>();
    private final Set<Integer> changedArities = new HashSet<>();

    ReviewJavaCallerTrace(Map<String, String> sources) {
        this.sources = sources;
    }

    static String ownerStem(String owner) {
        return simpleName(owner).replaceFirst("(Service|Controller|Repository|Mapper|Worker|Client|Impl)+$", "");
    }

    static int priority(String path, String owner, String stem) {
        if (path.equals(owner)) return 0;
        if (stem.length() >= 3 && simpleName(path).contains(stem)) return 1;
        return 2;
    }

    private static String simpleName(String path) {
        return path.substring(path.lastIndexOf('/') + 1).replaceFirst("\\.[^.]+$", "");
    }

    List<Hit> find(String owner, String term, boolean trace, int limit) {
        return find(owner, term, trace, limit, null);
    }

    List<Hit> find(String owner, String term, boolean trace, int limit, List<String> headDiff) {
        CompilationUnit target = unit(owner);
        TypeDeclaration<?> type = target == null ? null : target.getTypes().stream()
            .filter(t -> t.getNameAsString().equals(simpleName(owner))).findFirst().orElse(null);
        if (type != null && headDiff != null && type.getMethodsByName(term).size() > 1) {
            preferChangedOverloads(type, term, sources.get(owner), headDiff);
        }
        walk(type, simpleName(owner), term, null, 1, trace ? 3 : 1, limit);
        return results;
    }

    private void preferChangedOverloads(TypeDeclaration<?> type, String term, String source, List<String> chunks) {
        String[] rows = source.split("\\r?\\n", -1);
        Set<Integer> arities = new HashSet<>();
        Map<Integer, String> additions = new DiffHunkParser().evidenceAdditions(chunks);
        for (Map.Entry<Integer, String> row : additions.entrySet()) {
            int line = row.getKey();
            if (line > rows.length || !rows[line - 1].equals(row.getValue())) return;
            for (MethodDeclaration method : type.getMethodsByName(term)) {
                if (method.getRange().isPresent() && method.getBegin().get().line <= line
                        && method.getEnd().get().line >= line) arities.add(method.getParameters().size());
            }
        }
        changedArities.addAll(arities);
    }

    private void walk(TypeDeclaration<?> type, String className, String name, MethodDeclaration expected,
                      int hop, int maxHops, int limit) {
        String symbol = className + "." + name;
        if (!visited.add(symbol)) return;
        List<Hit> candidates = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            String path = entry.getKey();
            if (!entry.getValue().contains(name)) continue;
            CompilationUnit cu = unit(path);
            if (cu == null) {
                if (hop == 1) possibleCalls(path, entry.getValue(), name, candidates, limit);
                continue;
            }
            for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
                if (!name.equals(call.getNameAsString()) || !call.getName().getBegin().isPresent()) continue;
                MethodDeclaration caller = call.findAncestor(MethodDeclaration.class).orElse(null);
                TypeDeclaration<?> enclosing = call.findAncestor(TypeDeclaration.class).orElse(null);
                if (enclosing == null) continue;
                String receiver = receiverType(call, enclosing, caller);
                if (receiver != null && !matchesType(cu, receiver, className, type)) continue;
                if (receiver == null && hop > 1) continue;
                if (expected != null && !accepts(expected, call.getArguments().size())) continue;

                int matching = 0;
                MethodDeclaration declaration = null;
                if (type != null) {
                    for (MethodDeclaration method : type.getMethodsByName(name)) {
                        if (accepts(method, call.getArguments().size())) {
                            declaration = method;
                            matching++;
                        }
                    }
                    if (matching == 0 && !type.getMethodsByName(name).isEmpty()) continue;
                }
                String callerName = caller == null ? "<initializer>" : caller.getNameAsString();
                String origin = enclosing.getNameAsString() + "." + callerName;
                if (hop > 1 && visited.contains(origin)) continue;
                int line = call.getName().getBegin().get().line;
                int rank = receiver == null ? 2 : matching > 1 ? 1 : 0;
                String confidence = rank == 2 ? "possible, receiver unresolved"
                    : rank == 1 ? "ambiguous overload" : "inferred";
                String hint = "Java caller " + callerName + " at " + line + ", hop " + hop + ": "
                    + origin + " -> " + symbol + " (" + confidence + ")";
                if (rank == 0 && matching == 1) hint += literalArguments(declaration, call);
                int start = line - 4;
                int end = line + 4;
                if (caller != null && caller.getRange().isPresent()) {
                    int first = caller.getRange().get().begin.line;
                    int last = caller.getRange().get().end.line;
                    if (last - first <= 16) {
                        start = first;
                        end = last;
                    } else {
                        hint += ", method lines " + first + "-" + last;
                    }
                }
                Hit hit = new Hit(path, start, end, line, hint, rank);
                hit.preferred = hop == 1 && matching == 1 && changedArities.contains(declaration.getParameters().size());
                if (rank == 0 && caller != null && matching == 1) {
                    hit.type = enclosing;
                    hit.method = caller;
                }
                candidates.add(hit);
            }
        }
        candidates.sort(Comparator.comparingInt((Hit hit) -> hit.rank).thenComparing(hit -> !hit.preferred));
        for (Hit hit : candidates) {
            if (results.size() >= limit) return;
            results.add(hit);
            if (hop < maxHops && hit.method != null && results.size() < limit) {
                walk(hit.type, hit.type.getNameAsString(), hit.method.getNameAsString(), hit.method,
                    hop + 1, maxHops, limit);
            }
        }
    }

    private String literalArguments(MethodDeclaration declaration, MethodCallExpr call) {
        StringJoiner values = new StringJoiner(", ");
        for (int i = 0; i < Math.min(declaration.getParameters().size(), 8); i++) {
            if (declaration.getParameter(i).isVarArgs()) break;
            Expression arg = call.getArgument(i);
            if (!arg.isBooleanLiteralExpr() && !arg.isNullLiteralExpr() && !arg.isIntegerLiteralExpr()) continue;
            String name = declaration.getParameter(i).getNameAsString();
            if (name.length() > 36 || name.matches("(?i).*(password|passwd|token|secret|key|credential|auth).*")) continue;
            String value = arg.isIntegerLiteralExpr() ? arg.asIntegerLiteralExpr().getValue()
                : arg.isNullLiteralExpr() ? "null" : Boolean.toString(arg.asBooleanLiteralExpr().getValue());
            if (value.matches("0|[1-9][0-9]{0,2}|true|false|null")) values.add(name + "=" + value);
        }
        return values.length() == 0 ? "" : " [observed arguments: " + values + "]";
    }

    private boolean matchesType(CompilationUnit cu, String receiver, String className, TypeDeclaration<?> type) {
        if (!receiver.equals(className) && !receiver.endsWith("." + className)) return false;
        if (type == null || !type.getFullyQualifiedName().isPresent()) return true;
        String expected = type.getFullyQualifiedName().get();
        if (receiver.indexOf('.') >= 0) return expected.equals(receiver);
        for (ImportDeclaration item : cu.getImports()) {
            if (!item.isStatic() && !item.isAsterisk() && item.getNameAsString().endsWith("." + className)) {
                return item.getNameAsString().equals(expected);
            }
        }
        return true;
    }

    private boolean accepts(MethodDeclaration method, int args) {
        int size = method.getParameters().size();
        return size > 0 && method.getParameter(size - 1).isVarArgs() ? args >= size - 1 : args == size;
    }

    // Only simple receivers give us a local type hint. Never assume the return type of another call.
    private String receiverType(MethodCallExpr call, TypeDeclaration<?> enclosing, MethodDeclaration caller) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            // An unqualified call may be inherited or statically imported.
            return enclosing.getMethodsByName(call.getNameAsString()).isEmpty() ? null : enclosing.getNameAsString();
        }
        if (scope.isThisExpr()) return enclosing.getNameAsString();
        if (scope.isObjectCreationExpr()) return scope.asObjectCreationExpr().getType().getNameWithScope();
        String field;
        if (scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr()) {
            field = scope.asFieldAccessExpr().getNameAsString();
        } else if (scope.isNameExpr()) {
            field = scope.asNameExpr().getNameAsString();
            if (caller != null) {
                if (caller.getParameterByName(field).isPresent()) {
                    return typeName(caller.getParameterByName(field).get().getType());
                }
                for (VariableDeclarator local : caller.findAll(VariableDeclarator.class)) {
                    if (!local.getNameAsString().equals(field) || !local.getBegin().isPresent()
                        || !local.getBegin().get().isBefore(call.getBegin().get())) continue;
                    Node block = local.findAncestor(BlockStmt.class).orElse(null);
                    if (block != null && block.isAncestorOf(call)) return typeName(local.getType());
                }
            }
            if (Character.isUpperCase(field.charAt(0)) && !enclosing.getFieldByName(field).isPresent()) return field;
        } else {
            return null;
        }
        return enclosing.getFieldByName(field).map(declaration -> typeName(declaration.getElementType())).orElse(null);
    }

    private String typeName(Type type) {
        return type.isClassOrInterfaceType() ? type.asClassOrInterfaceType().getNameWithScope() : null;
    }

    private CompilationUnit unit(String path) {
        if (!path.endsWith(".java") || !sources.containsKey(path)) return null;
        if (!units.containsKey(path)) {
            CompilationUnit unit = null;
            try {
                ParseResult<CompilationUnit> parsed = parser.parse(sources.get(path));
                if (parsed.isSuccessful()) unit = parsed.getResult().orElse(null);
            } catch (RuntimeException invalid) {
                // An incomplete source can provide a textual candidate, never a transitive edge.
            }
            units.put(path, unit);
        }
        return units.get(path);
    }

    private void possibleCalls(String path, String content, String name, List<Hit> candidates, int limit) {
        Pattern invocation = Pattern.compile("(?<![\\w$])" + Pattern.quote(name) + "\\s*\\(");
        String[] lines = content.split("\\r?\\n", -1);
        int matches = 0;
        for (int i = 0; i < lines.length && matches < limit; i++) {
            if (invocation.matcher(lines[i]).find()) {
                candidates.add(new Hit(path, i - 3, i + 5, i + 1, "possible call, hop 1 (text only)", 3));
                matches++;
            }
        }
    }

    static final class Hit {
        final String path;
        final int start;
        final int end;
        final int line;
        final String hint;
        final int rank;
        private boolean preferred;
        private TypeDeclaration<?> type;
        private MethodDeclaration method;

        Hit(String path, int start, int end, int line, String hint, int rank) {
            this.path = path;
            this.start = start;
            this.end = end;
            this.line = line;
            this.hint = hint;
            this.rank = rank;
        }
    }
}
