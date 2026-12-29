package com.vemo.codereview.platform.gitlab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.platform.gitlab.service.GitLabCommentPublisher;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.entity.CodeReviewCommentCodeSnapshotEntity;
import com.vemo.codereview.review.entity.CodeReviewCommentEntity;
import com.vemo.codereview.review.entity.CodeReviewResultEntity;
import com.vemo.codereview.review.mapper.ReviewCommentCodeSnapshotMapper;
import com.vemo.codereview.review.mapper.ReviewCommentStoreMapper;
import com.vemo.codereview.review.mapper.ReviewResultStoreMapper;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.jdbc.Sql;

@SpringBootTest(classes = CodeReviewerApplication.class)
@TestPropertySource(properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:gitlab-publisher-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "spring.datasource.username=sa",
    "spring.datasource.password="
})
@Sql(scripts = "/db/schema.sql")
class GitLabCommentPublisherTest {

    @Autowired
    private GitLabCommentPublisher gitLabCommentPublisher;

    @Autowired
    private ReviewResultStoreMapper codeReviewResultMapper;

    @Autowired
    private ReviewCommentStoreMapper codeReviewCommentMapper;

    @Autowired
    private ReviewCommentCodeSnapshotMapper snapshots;

    @MockBean
    private GitLabReviewTargetService gitLabReviewTargetService;

    @Test
    void shouldPublishResultAsMergeRequestNoteAndMarkCommentsPosted() {
        Date now = new Date();

        CodeReviewResultEntity result = new CodeReviewResultEntity();
        result.setTaskId(101L);
        result.setProviderName("openai-compatible");
        result.setModelName("deepseek-chat");
        result.setRiskLevel("HIGH");
        result.setSummary("Found one issue");
        result.setAdvice("Fix before merge");
        result.setCreatedAt(now);
        codeReviewResultMapper.insert(result);

        CodeReviewCommentEntity comment = new CodeReviewCommentEntity();
        comment.setResultId(result.getId());
        comment.setFilePath("src/main/java/com/example/A.java");
        comment.setLineNo(12);
        comment.setSeverity("HIGH");
        comment.setCategory("STYLE");
        comment.setMessage("Rename variable");
        comment.setSuggestion("Use a meaningful name");
        comment.setCommentHash("hash-1");
        comment.setIsPosted(Boolean.FALSE);
        comment.setCreatedAt(now);
        codeReviewCommentMapper.insert(comment);

        boolean firstPublish = gitLabCommentPublisher.publishMergeRequest(1001L, "7", result);
        CodeReviewCommentEntity savedComment = codeReviewCommentMapper.selectById(comment.getId());

        assertTrue(firstPublish);
        assertNotNull(savedComment.getPostedAt());
        assertEquals(Boolean.TRUE, savedComment.getIsPosted());
        verify(gitLabReviewTargetService, times(1))
            .publishMergeRequestNote(org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(1001L),
                org.mockito.ArgumentMatchers.eq("7"),
                org.mockito.ArgumentMatchers.contains("Found one issue"),
                org.mockito.ArgumentMatchers.isNull());

        boolean secondPublish = gitLabCommentPublisher.publishMergeRequest(1001L, "7", result);
        assertFalse(secondPublish);
        verify(gitLabReviewTargetService, times(1))
            .publishMergeRequestNote(org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(1001L),
                org.mockito.ArgumentMatchers.eq("7"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void shouldPublishResultAsCommitNote() {
        Date now = new Date();

        CodeReviewResultEntity result = new CodeReviewResultEntity();
        result.setTaskId(102L);
        result.setProviderName("openai-compatible");
        result.setModelName("deepseek-chat");
        result.setRiskLevel("MEDIUM");
        result.setSummary("Push review summary");
        result.setAdvice("Fix before release");
        result.setCreatedAt(now);
        codeReviewResultMapper.insert(result);

        CodeReviewCommentEntity comment = new CodeReviewCommentEntity();
        comment.setResultId(result.getId());
        comment.setFilePath("src/main/java/com/example/B.java");
        comment.setLineNo(18);
        comment.setSeverity("MEDIUM");
        comment.setCategory("STYLE");
        comment.setMessage("Rename field");
        comment.setSuggestion("Use a domain name");
        comment.setCommentHash("hash-2");
        comment.setIsPosted(Boolean.FALSE);
        comment.setCreatedAt(now);
        codeReviewCommentMapper.insert(comment);

        boolean published = gitLabCommentPublisher.publishCommit(1001L, "abcdef123456", result);

        assertTrue(published);
        verify(gitLabReviewTargetService, times(1))
            .publishCommitNote(org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(1001L),
                org.mockito.ArgumentMatchers.eq("abcdef123456"),
                org.mockito.ArgumentMatchers.contains("Push review summary"),
                org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void shouldPublishOnePushRangeSummaryToAfterSha() {
        Date now = new Date();
        CodeReviewResultEntity result = new CodeReviewResultEntity();
        result.setTaskId(103L);
        result.setProviderName("openai-compatible");
        result.setModelName("model");
        result.setRiskLevel("HIGH");
        result.setSummary("Range summary");
        result.setCreatedAt(now);
        codeReviewResultMapper.insert(result);
        CodeReviewCommentEntity comment = new CodeReviewCommentEntity();
        comment.setResultId(result.getId());
        comment.setFilePath("src/A.java");
        comment.setLineNo(42);
        comment.setSeverity("HIGH");
        comment.setCategory("Correctness");
        comment.setMessage("Issue");
        comment.setCommentHash("range-hash");
        comment.setIsPosted(Boolean.FALSE);
        comment.setCreatedAt(now);
        codeReviewCommentMapper.insert(comment);
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setPushBranch("test-cr");
        context.setBeforeSha("base-a");
        context.setAfterSha("head-c");
        context.setCommitCount(3);

        boolean published = gitLabCommentPublisher.publishPushRange(
            null, 1001L, context, result, null);

        assertTrue(published);
        verify(gitLabReviewTargetService, times(1)).publishCommitNote(
            org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(1001L),
            org.mockito.ArgumentMatchers.eq("head-c"),
            org.mockito.ArgumentMatchers.argThat(body -> body.contains("test-cr")
                && body.contains("base-a..head-c") && body.contains("src/A.java") && body.contains("42")),
            org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void shouldPublishMergedMrCommitRegardlessOfMrPostedState() {
        Date now = new Date();
        Date originalPostedAt = new Date(1_700_000_000_000L);
        CodeReviewResultEntity result = new CodeReviewResultEntity();
        result.setTaskId(104L);
        result.setProviderName("openai-compatible");
        result.setModelName("model");
        result.setRiskLevel("HIGH");
        result.setSummary("Found one issue");
        result.setAdvice("Fix before release");
        result.setCreatedAt(now);
        codeReviewResultMapper.insert(result);

        CodeReviewCommentEntity comment = new CodeReviewCommentEntity();
        comment.setResultId(result.getId());
        comment.setFilePath("src/main/java/com/example/A.java");
        comment.setLineNo(42);
        comment.setSeverity("HIGH");
        comment.setCategory("Correctness");
        comment.setMessage("Issue");
        comment.setSuggestion("Fix it");
        comment.setCommentHash("merged-mr-posted-hash");
        comment.setIsPosted(Boolean.TRUE);
        comment.setPostedAt(originalPostedAt);
        comment.setCreatedAt(now);
        codeReviewCommentMapper.insert(comment);

        boolean published = gitLabCommentPublisher.publishMergedMrCommit(
            null, 1001L, "merge-sha", "Review lifecycle", "test-cr", result, null);

        assertTrue(published);
        verify(gitLabReviewTargetService, times(1)).publishCommitNote(
            org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(1001L),
            org.mockito.ArgumentMatchers.eq("merge-sha"),
            org.mockito.ArgumentMatchers.argThat(body -> body.contains("AI Code Review - Merged MR")
                && body.contains("Review lifecycle") && body.contains("test-cr")
                && body.contains("merge-sha") && body.contains("Found one issue")
                && body.contains("src/main/java/com/example/A.java")),
            org.mockito.ArgumentMatchers.isNull());
        CodeReviewCommentEntity savedComment = codeReviewCommentMapper.selectById(comment.getId());
        assertEquals(Boolean.TRUE, savedComment.getIsPosted());
        assertEquals(originalPostedAt, savedComment.getPostedAt());
    }

    @Test
    void shouldPublishMergedMrCommitWhenReviewHasNoComments() {
        Date now = new Date();
        CodeReviewResultEntity result = new CodeReviewResultEntity();
        result.setTaskId(105L);
        result.setProviderName("openai-compatible");
        result.setModelName("model");
        result.setRiskLevel("LOW");
        result.setSummary("Review passed");
        result.setCreatedAt(now);
        codeReviewResultMapper.insert(result);

        boolean published = gitLabCommentPublisher.publishMergedMrCommit(
            null, 1001L, "merge-empty-sha", "No issue MR", "test-cr", result, null);

        assertTrue(published);
        verify(gitLabReviewTargetService, times(1)).publishCommitNote(
            org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(1001L),
            org.mockito.ArgumentMatchers.eq("merge-empty-sha"),
            org.mockito.ArgumentMatchers.contains("No issues requiring fixes were found."),
            org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void shouldKeepUnconfirmedFindingsSeparateFromLegacyCommentsWithoutSnapshots() {
        CodeReviewResultEntity result = resultWithPendingFinding(106L);
        CodeReviewCommentEntity confirmed = new CodeReviewCommentEntity();
        confirmed.setResultId(result.getId());
        confirmed.setFilePath("Confirmed.java");
        confirmed.setLineNo(13);
        confirmed.setSeverity("MEDIUM");
        confirmed.setCategory("Correctness");
        confirmed.setMessage("已确认的问题");
        confirmed.setSuggestion("修复明确问题");
        confirmed.setCommentHash("confirmed");
        confirmed.setCreatedAt(new Date());
        codeReviewCommentMapper.insert(confirmed);

        assertTrue(gitLabCommentPublisher.publishMergeRequest(1001L, "19", result));
        assertFalse(gitLabCommentPublisher.publishMergeRequest(1001L, "19", result));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(gitLabReviewTargetService).publishMergeRequestNote(ArgumentMatchers.isNull(), ArgumentMatchers.eq(1001L),
            ArgumentMatchers.eq("19"), body.capture(), ArgumentMatchers.isNull());
        String note = body.getValue();
        int boundary = note.indexOf("## 待确认");
        assertTrue(boundary > note.indexOf("## 明确问题"));
        assertTrue(note.substring(0, boundary).contains("已确认的问题"));
        assertTrue(note.substring(0, boundary).contains("修复明确问题"));
        assertTrue(note.substring(0, boundary).contains("Line: 13"));
        assertFalse(note.substring(0, boundary).contains("可疑分支"));
        assertTrue(note.substring(boundary).contains("可疑分支"));
        assertTrue(note.substring(boundary).contains("Pending.java"));
        assertTrue(note.substring(boundary).contains("不阻断合并"));
        assertFalse(note.substring(boundary).contains("Line:"));
        assertFalse(note.contains("CRITICAL"));
        assertFalse(note.contains("禁止合并"));
    }

    @Test
    void shouldPublishOnlyPendingFindingsAsNonBlockingChecksOnMergedCommit() {
        CodeReviewResultEntity result = resultWithPendingFinding(107L);

        assertTrue(gitLabCommentPublisher.publishMergedMrCommit(
            null, 1001L, "merge-pending", "Review", "main", result, null));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(gitLabReviewTargetService).publishCommitNote(ArgumentMatchers.isNull(), ArgumentMatchers.eq(1001L),
            ArgumentMatchers.eq("merge-pending"), body.capture(), ArgumentMatchers.isNull());
        assertTrue(body.getValue().contains("## 待确认"));
        assertTrue(body.getValue().contains("可疑分支"));
        assertFalse(body.getValue().contains("## 明确问题"));
        assertFalse(body.getValue().contains("禁止合并"));
        assertFalse(body.getValue().contains("CRITICAL"));
        assertFalse(body.getValue().contains("No issues requiring fixes were found."));
    }

    private CodeReviewResultEntity resultWithPendingFinding(Long taskId) {
        Date now = new Date();
        CodeReviewResultEntity result = new CodeReviewResultEntity();
        result.setTaskId(taskId);
        result.setProviderName("provider");
        result.setModelName("model");
        result.setRiskLevel("CRITICAL");
        result.setSummary("禁止合并");
        result.setAdvice("禁止合并");
        result.setCreatedAt(now);
        codeReviewResultMapper.insert(result);

        CodeReviewCommentEntity pending = new CodeReviewCommentEntity();
        pending.setResultId(result.getId());
        pending.setFilePath("Pending.java");
        pending.setLineNo(77);
        pending.setSeverity("CRITICAL");
        pending.setCategory("项目硬性规范");
        pending.setMessage("可疑分支");
        pending.setSuggestion("禁止合并");
        pending.setCommentHash("pending");
        pending.setCreatedAt(now);
        codeReviewCommentMapper.insert(pending);

        CodeReviewCommentCodeSnapshotEntity snapshot = new CodeReviewCommentCodeSnapshotEntity();
        snapshot.setCommentId(pending.getId());
        snapshot.setFilePath(pending.getFilePath());
        snapshot.setEvidenceType("NEEDS_CONFIRMATION");
        snapshot.setCreatedAt(now);
        snapshots.insert(snapshot);
        return result;
    }
}
