package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.config.ReviewRuleProperties;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffChunkService;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.FallbackLineWindowExpansionStrategy;
import com.vemo.codereview.review.service.JavaSemanticContextExpansionStrategy;
import com.vemo.codereview.review.service.PromptBuilderService;
import com.vemo.codereview.review.service.ReviewBatchPlanner;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import com.vemo.codereview.review.service.ReviewContextEnrichmentService;
import com.vemo.codereview.review.service.ReviewContextRiskAnalyzer;
import com.vemo.codereview.review.service.ReviewRefResolver;
import com.vemo.codereview.review.service.ReviewRelatedSourceService;
import com.vemo.codereview.review.service.ReviewRuleService;
import com.vemo.codereview.review.service.ReviewSemanticUnitPlanner;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// Opt-in with -Dtest=ReviewHistoryReplayIT. Requires local Git history, never calls GitLab or a model.
class ReviewHistoryReplayIT {
    @ParameterizedTest
    @ValueSource(strings = {"e256331", "1255971", "12fc08f", "7c32438", "79924b3", "4a714bb", "cfca2f4",
        "6711db2", "5675f9e", "8575dca", "c4387e9", "c60e201", "8facb07", "9f205b1", "a6eea62"})
    void shouldRenderEveryPatchExactlyOnce(String commit) throws Exception {
        replay(commit, false);
    }

    @Test
    void shouldRenderClientSerializerAndHelperFromSameHistoricalRevision() throws Exception {
        replay("12fc08f", true);
    }

    @Test
    void shouldKeepAtomicCompletionAndSkippedFixStatusInOnePrompt() throws Exception {
        replay("60afb41", true);
    }

    private void replay(String commit, boolean probe) throws Exception {
        GitLabReviewTargetService repository = mock(GitLabReviewTargetService.class);
        String sha = git("rev-parse", commit).trim();
        String base = git("rev-parse", sha + "^").trim();
        GitLabChangesPayload changes = new GitLabChangesPayload();
        changes.setChanges(new ArrayList<>());
        for (String path : git("diff", "--name-only", "--diff-filter=AM", sha + "^", sha, "--", "src/main/java").split("\n")) {
            if (!path.endsWith(".java")) continue;
            String diff = git("diff", "--no-color", "--no-ext-diff", "--no-textconv", "-U3", sha + "^", sha, "--", path);
            int header = diff.indexOf("\n@@ ");
            assertTrue(header >= 0, path);
            GitLabChangesPayload.Change change = new GitLabChangesPayload.Change();
            change.setOldPath(path);
            change.setNewPath(path);
            change.setDiff(diff.substring(header + 1));
            change.setNewFile(change.getDiff().startsWith("@@ -0,0"));
            changes.getChanges().add(change);
            if (!change.getNewFile() && new DiffHunkParser().parseHunks(change.getDiff()).stream()
                    .anyMatch(h -> h.getLines().stream().noneMatch(l -> l.getKind() == DiffHunkParser.Kind.ADDED))) {
                when(repository.getRepositoryFileRaw(null, 1L, path, base, null)).thenReturn(git("show", base + ":" + path));
            }
            when(repository.getRepositoryFileRaw(null, 1L, path, sha, null)).thenReturn(git("show", sha + ":" + path));
        }

        AppProperties properties = new AppProperties();
        ChangeReviewFilter filter = new ChangeReviewFilter();
        ReviewRuleService rules = new ReviewRuleService(new ReviewRuleProperties());
        rules.init();
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setProjectId(1L);
        context.setTargetType("commit");
        context.setTargetId(sha);
        context.setTargetRef(base);
        context.setTargetTitle(git("log", "-1", "--format=%s", sha).trim());
        context.setProjectPromptContent(rules.getDefaultPromptText());
        context.setMergeRequestChanges(changes);
        new ReviewContextEnrichmentService(filter, repository, new ReviewRefResolver(null, new ObjectMapper()),
            new DiffHunkParser(), new ReviewContextRiskAnalyzer(properties), new ReviewContextBudgetService(properties),
            new FallbackLineWindowExpansionStrategy(), Collections.singletonList(new JavaSemanticContextExpansionStrategy()))
            .enrich(context, new ProjectProfileEntity(), 1L, null, null);
        List<ReviewSemanticUnit> units = new ReviewSemanticUnitPlanner(filter, new DiffHunkParser()).plan(context, true);
        if (probe && "12fc08f".equals(commit)) {
            String client = "web-ui/src/views/projects/ProjectListView.vue";
            properties.getReviewContext().getRelatedSourcePaths().put(1L, Collections.singletonList(client));
            when(repository.getRepositoryFileRaw(null, 1L, client, sha, null)).thenReturn(git("show", sha + ":" + client));
        }
        new ReviewRelatedSourceService(properties, filter, repository, new DiffHunkParser())
            .attach(context, units, 1L, null, null);
        List<ReviewExecutionBatch> batches = new ReviewBatchPlanner(new ReviewContextBudgetService(properties)).plan(units, 8192);
        LlmRuntimeConfig model = new LlmRuntimeConfig();
        model.setMaxTokens(8192);
        model.setModelName("offline");
        LlmGatewayService gateway = new LlmGatewayService(null, null, new ObjectMapper());
        PromptBuilderService builder = new PromptBuilderService(filter, new DiffChunkService(), rules);
        Map<String, StringBuilder> rendered = new HashMap<>();
        long bytes = 0;
        long peak = 0;
        boolean evidence = false;
        for (int i = 0; i < batches.size(); i++) {
            ReviewPromptPayload prompt = builder.build(context, batches.get(i), i + 1, batches.size());
            StringBuilder source = new StringBuilder();
            if (Boolean.getBoolean("review.replay.verbose")) {
                for (ReviewPromptPayload.PromptFilePayload file : prompt.getFiles()) {
                    System.out.printf("PACK,%s,%d,%s,%d,%d,%d,%d%n", commit, i + 1,
                        file.getFilePath().substring(file.getFilePath().lastIndexOf('/') + 1),
                        batches.get(i).getEstimatedInputTokens(),
                        file.getDiffChunks().stream().mapToInt(String::length).sum(),
                        file.getContextSnippets().stream().mapToInt(c -> c.getContent().length()).sum(),
                        file.getOldSnippets().stream().mapToInt(c -> c.getContent().length()).sum());
                }
            }
            for (ReviewPromptPayload.PromptFilePayload file : prompt.getFiles()) {
                file.getDiffChunks().forEach(source::append);
                file.getContextSnippets().forEach(snippet -> source.append(snippet.getContent()));
                file.getRelatedSnippets().forEach(snippet -> {
                    assertTrue(snippet.getTitle().endsWith("@" + sha));
                    source.append(snippet.getContent());
                });
            }
            if ("9f205b1".equals(commit)) {
                evidence |= source.indexOf("reviewStateService.claimTaskRunning") >= 0
                    && source.indexOf("reviewTaskWorker.processClaimed") >= 0
                    && source.indexOf("catch (RuntimeException ex)") >= 0;
            } else if ("60afb41".equals(commit)) {
                evidence |= source.indexOf("if (completedAtomically)") >= 0
                    && source.indexOf("task.setFixStatus(ReviewFixStatus.TO_BE_FIXED.name())") >= 0
                    && source.indexOf("public MrReviewCompletion completeMrReview") >= 0
                    && source.indexOf("task.setStatus(ReviewTaskLifecycle.SUCCESS.name())") >= 0;
            } else if ("12fc08f".equals(commit)) {
                boolean related = source.indexOf("supportedFileExtensions: normalizeText(projectForm.supportedFileExtensions)") >= 0
                    && source.indexOf("const normalizeText =") >= 0 && source.indexOf("value.trim() : undefined") >= 0;
                assertEquals(probe, related);
                evidence |= related && source.indexOf("request.getSupportedFileExtensions() == null") >= 0;
            }
            long size = gateway.requestBodyBytes(model, prompt);
            bytes += size;
            peak = Math.max(peak, size);
            for (ReviewPromptPayload.PromptFilePayload file : prompt.getFiles()) {
                StringBuilder patch = rendered.computeIfAbsent(file.getFilePath(), key -> new StringBuilder());
                file.getDiffChunks().forEach(patch::append);
            }
        }
        long chars = 0;
        assertEquals(changes.getChanges().size(), rendered.size());
        for (GitLabChangesPayload.Change change : changes.getChanges()) {
            assertTrue(change.getDiff().contentEquals(rendered.get(change.getNewPath())), change.getNewPath());
            chars += change.getDiff().length();
        }
        if (probe || "9f205b1".equals(commit)) {
            assertTrue(evidence, "Expected failure-path evidence together in at least one prompt for " + commit);
            System.out.println("EVIDENCE," + commit + ",co-visible");
        }
        if (probe) return;
        System.out.printf("REPLAY,%s,%d,%d,%d,%d,%d,%d%n", commit, rendered.size(), units.size(), batches.size(),
            chars, bytes, peak);
    }

    private String git(String... args) throws Exception {
        List<String> command = new ArrayList<>(Arrays.asList(args));
        command.add(0, "git");
        Process child = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (InputStream input = child.getInputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) data.write(buffer, 0, read);
        }
        assertEquals(0, child.waitFor(), command.toString());
        return data.toString(StandardCharsets.UTF_8.name());
    }
}
