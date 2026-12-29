package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class ReviewBatchPlanner {
    private static final Pattern CALL = Pattern.compile("\\b([A-Za-z]\\w{2,100})\\.(\\w{2,100})\\s*\\(");
    private static final int SUMMARY_OUTPUT_TOKENS = 800;
    private final ReviewContextBudgetService budget;

    public ReviewBatchPlanner(ReviewContextBudgetService budget) {
        this.budget = budget;
    }

    public List<ReviewExecutionBatch> plan(List<ReviewSemanticUnit> units, Integer maxOutputTokens) {
        if (maxOutputTokens == null || maxOutputTokens <= 0) {
            throw new DomainException("LLM_MAX_TOKENS_INVALID", "Model maxTokens must be positive");
        }
        List<ReviewExecutionBatch> result = new ArrayList<ReviewExecutionBatch>();
        if (units == null) return result;
        // Preserve encounter order within a file. Prefer keeping an interface, its implementation
        // and tests together, or a Mapper.java and its Mapper.xml, when the budget permits.
        Map<String, Map<String, List<ReviewSemanticUnit>>> families = new LinkedHashMap<>();
        for (ReviewSemanticUnit unit : units) {
            String path = unit.getFilePath();
            families.computeIfAbsent(family(path), key -> new LinkedHashMap<>())
                .computeIfAbsent(path, key -> new ArrayList<>()).add(unit);
        }
        linkJavaCalls(families, units, maxOutputTokens);
        ReviewExecutionBatch current = new ReviewExecutionBatch();
        for (Map<String, List<ReviewSemanticUnit>> family : families.values()) {
            ReviewExecutionBatch group = new ReviewExecutionBatch();
            family.values().forEach(file -> file.forEach(group::add));
            if (fits(group, maxOutputTokens)) {
                current = append(current, group, result, maxOutputTokens);
                continue;
            }
            for (List<ReviewSemanticUnit> file : family.values()) {
                ReviewExecutionBatch wholeFile = new ReviewExecutionBatch();
                file.forEach(wholeFile::add);
                if (fits(wholeFile, maxOutputTokens)) {
                    current = append(current, wholeFile, result, maxOutputTokens);
                    continue;
                }
                if (!current.isEmpty()) result.add(current);
                current = new ReviewExecutionBatch();
                for (ReviewSemanticUnit unit : file) {
                    if (!current.isEmpty() && !fits(1,
                            current.getEstimatedInputTokens() + current.additionalInputTokens(unit),
                            current.getEstimatedOutputTokens() + current.additionalOutputTokens(unit), maxOutputTokens)) {
                        result.add(current);
                        current = new ReviewExecutionBatch();
                    }
                    current.add(unit);
                }
            }
        }
        if (!current.isEmpty()) result.add(current);
        // A raw hunk is indivisible. Drop an oversized optional declaration before making a request.
        int limit = budget.maxBatchInputTokens();
        if (limit > 0) {
            result.replaceAll(batch -> batch.getUnits().size() == 1 && batch.getEstimatedInputTokens() > limit
                && !batch.getIncludedSnippets().isEmpty() ? batch.withoutContext() : batch);
        }
        return result;
    }

    private ReviewExecutionBatch append(ReviewExecutionBatch current, ReviewExecutionBatch group,
                                        List<ReviewExecutionBatch> result, int output) {
        if (current.isEmpty()) return group;
        if (fitsTogether(current, group, output)) {
            group.getUnits().forEach(current::add);
            return current;
        }
        result.add(current);
        return group;
    }

    private boolean fits(ReviewExecutionBatch batch, int output) {
        return fits(batch.getFilePaths().size(), batch.getEstimatedInputTokens(),
            batch.getEstimatedOutputTokens(), output);
    }

    private boolean fits(int files, int inputTokens, int outputTokens, int output) {
        return files <= Math.max(1, budget.maxFiles())
            && (budget.maxBatchInputTokens() <= 0 || inputTokens <= budget.maxBatchInputTokens())
            && outputTokens <= output - SUMMARY_OUTPUT_TOKENS;
    }

    // A lexical affinity hint, not a claim that a Java call was resolved. Each family can join
    // one other family, so a widely used service cannot pull the entire change into one group.
    private void linkJavaCalls(Map<String, Map<String, List<ReviewSemanticUnit>>> families,
                               List<ReviewSemanticUnit> units, int output) {
        Map<String, String> receivers = new LinkedHashMap<>();
        Map<String, ReviewExecutionBatch> sizes = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, List<ReviewSemanticUnit>>> entry : families.entrySet()) {
            String name = entry.getKey();
            if (name.isEmpty() || entry.getValue().keySet().stream().noneMatch(path -> path.endsWith(".java"))) continue;
            receivers.put(Character.toLowerCase(name.charAt(0)) + name.substring(1), name);
            receivers.put(name, name);
            ReviewExecutionBatch batch = new ReviewExecutionBatch();
            entry.getValue().values().forEach(file -> file.forEach(batch::add));
            sizes.put(name, batch);
        }
        Map<String, Map<String, Set<String>>> calls = new LinkedHashMap<>();
        for (ReviewSemanticUnit unit : units) {
            if (!unit.getFilePath().endsWith(".java") || unit.getDiff() == null) continue;
            String caller = family(unit.getFilePath());
            for (String line : unit.getDiff().split("\n")) {
                if (!line.startsWith("+")) continue;
                Matcher match = CALL.matcher(line);
                while (match.find()) {
                    String callee = receivers.get(match.group(1));
                    if (callee == null || caller.equals(callee)) continue;
                    calls.computeIfAbsent(caller, key -> new LinkedHashMap<>())
                        .computeIfAbsent(callee, key -> new HashSet<>()).add(match.group(2));
                }
            }
        }
        Set<String> paired = new HashSet<>();
        calls.forEach((caller, targets) -> {
            if (paired.contains(caller)) return;
            ReviewExecutionBatch left = sizes.get(caller);
            if (left == null) return;
            String strongest = targets.keySet().stream().filter(target -> !paired.contains(target))
                .filter(target -> fitsTogether(left, sizes.get(target), output))
                .max(Comparator.comparingInt(target -> targets.get(target).size())).orElse(null);
            if (strongest == null) return;
            families.get(caller).putAll(families.remove(strongest));
            paired.add(caller);
            paired.add(strongest);
        });
    }

    private boolean fitsTogether(ReviewExecutionBatch left, ReviewExecutionBatch right, int output) {
        return fits(left.getFilePaths().size() + right.getFilePaths().size(),
            left.getEstimatedInputTokens() + right.getEstimatedInputTokens(),
            left.getEstimatedOutputTokens() + right.getEstimatedOutputTokens(), output);
    }

    private String family(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        int extension = name.lastIndexOf('.');
        String stem = extension < 1 ? name : name.substring(0, extension);
        return stem.replaceFirst("(?:Tests?|Spec)$", "").replaceFirst("Impl$", "");
    }
}
