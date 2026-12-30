package com.vemo.codereview.platform.gitlab.client;

import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.model.GitLabBranchPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabComparePayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitNoteRequest;
import com.vemo.codereview.platform.gitlab.model.GitLabNoteRequest;
import com.vemo.codereview.platform.gitlab.model.GitLabProjectPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabTreeEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@Slf4j
public class GitLabApiClient {

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final String DIFF_INCOMPLETE = "GITLAB_DIFF_INCOMPLETE";
    private static final String COMPARE_INCOMPLETE = "GITLAB_COMPARE_INCOMPLETE";
    private static final int PAGE_SIZE = 100;
    private static final Pattern NEXT_LINK = Pattern.compile("(?i);\\s*rel\\s*=\\s*\"?next\\b");
    private static final Pattern COMMIT_SHA = Pattern.compile("(?i)(?!0+$)(?:[0-9a-f]{40}|[0-9a-f]{64})");
    private static final Pattern UNSAFE_PATH = Pattern.compile("(?i)^[a-z]:|[\\\\\\p{Cntrl}]|%(?:00|25|2e|2f|5c)");

    private final GitLabProperties gitLabProperties;
    private final ObjectMapper objectMapper;
    private final OkHttpClient okHttpClient;

    @Autowired
    public GitLabApiClient(GitLabProperties gitLabProperties, ObjectMapper objectMapper) {
        this(gitLabProperties, objectMapper, buildClient(gitLabProperties));
    }

    public GitLabApiClient(GitLabProperties gitLabProperties, ObjectMapper objectMapper, OkHttpClient okHttpClient) {
        this.gitLabProperties = gitLabProperties;
        this.objectMapper = objectMapper;
        // PRIVATE-TOKEN is a custom header and must never follow a redirect.
        this.okHttpClient = okHttpClient.followRedirects()
            ? okHttpClient.newBuilder().followRedirects(false).build() : okHttpClient;
    }

    public GitLabProjectPayload getProjectByPath(String baseUrl, String projectPath, String token) {
        Request request = new Request.Builder()
            .url(resolveBaseUrl(baseUrl) + "/api/v4/projects/" + encodeProjectPath(projectPath))
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        return execute(request, GitLabProjectPayload.class);
    }

    public List<GitLabBranchPayload> listProjectBranches(String baseUrl, String projectPath, String token) {
        List<GitLabBranchPayload> branches = new ArrayList<GitLabBranchPayload>();
        String resolvedBaseUrl = resolveBaseUrl(baseUrl);
        String encodedProjectPath = encodeProjectPath(projectPath);
        String resolvedToken = resolveApiToken(token);
        int page = 1;
        while (true) {
            Request request = new Request.Builder()
                .url(resolvedBaseUrl + "/api/v4/projects/" + encodedProjectPath
                    + "/repository/branches?per_page=100&page=" + page)
                .header("PRIVATE-TOKEN", resolvedToken)
                .get()
                .build();
            Page<GitLabBranchPayload[]> result = executePage(request, GitLabBranchPayload[].class);
            if (result.body != null) {
                branches.addAll(Arrays.asList(result.body));
            }
            String nextPage = result.headers.get("X-Next-Page");
            if (!StringUtils.hasText(nextPage)) {
                break;
            }
            page = parseNextPage(nextPage, request.url().toString());
        }
        return branches;
    }

    public GitLabChangesPayload getMergeRequestChanges(String baseUrl, Long projectId, String mergeRequestIid, String token) {
        GitLabChangesPayload payload = fetchMergeRequestChanges(baseUrl, projectId, mergeRequestIid, token);
        if (payload == null || payload.getChanges() == null || Boolean.TRUE.equals(payload.getOverflow())) {
            throw new DomainException(DIFF_INCOMPLETE, "GitLab merge request file list is missing or overflowed");
        }
        String count = payload.getChangesCount();
        if (StringUtils.hasText(count) && !String.valueOf(payload.getChanges().size()).equals(count.trim())) {
            throw new DomainException(DIFF_INCOMPLETE, "GitLab merge request change count is capped or inconsistent");
        }
        validateDiffPaths(payload.getChanges(), DIFF_INCOMPLETE);
        return payload;
    }

    /** Raw response for engines that apply their own completeness policy. */
    public GitLabChangesPayload fetchMergeRequestChanges(String baseUrl, Long projectId, String mergeRequestIid, String token) {
        String url = resolveBaseUrl(baseUrl)
            + "/api/v4/projects/" + projectId
            + "/merge_requests/" + mergeRequestIid + "/changes";
        Request request = new Request.Builder()
            .url(url)
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        return execute(request, GitLabChangesPayload.class);
    }

    /** A partial history cannot prove which base a previous review used. Bound the extra read to one page. */
    public List<JsonNode> getCompleteMergeRequestVersions(String baseUrl, Long projectId, long iid, String token) {
        Request request = new Request.Builder()
            .url(resolveBaseUrl(baseUrl) + "/api/v4/projects/" + projectId
                + "/merge_requests/" + iid + "/versions?per_page=" + PAGE_SIZE)
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        Page<JsonNode[]> versions = executePage(request, JsonNode[].class);
        String total = versions.headers.get("X-Total");
        String pages = versions.headers.get("X-Total-Pages");
        if (versions.body == null || versions.body.length >= PAGE_SIZE
            || (StringUtils.hasText(total) && !Integer.toString(versions.body.length).equals(total))
            || (StringUtils.hasText(pages) && !"1".equals(pages))
            || hasNextPage(versions.headers, 1, "GITLAB_RESPONSE_PARSE_ERROR")) {
            return Collections.emptyList();
        }
        return Arrays.asList(versions.body);
    }

    public List<GitLabChangesPayload.Change> getCommitDiffFirstPage(
        String baseUrl, Long projectId, String commitSha, String token) {
        Request request = new Request.Builder()
            .url(commitDiffUrl(baseUrl, projectId, commitSha))
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .build();
        return Arrays.asList(execute(request, GitLabChangesPayload.Change[].class));
    }

    private String commitDiffUrl(String baseUrl, Long projectId, String commitSha) {
        return resolveBaseUrl(baseUrl) + "/api/v4/projects/" + projectId
            + "/repository/commits/" + encodeQueryParam(commitSha) + "/diff";
    }

    public List<GitLabChangesPayload.Change> getCommitDiff(String baseUrl, Long projectId, String commitSha, String token) {
        String endpoint = commitDiffUrl(baseUrl, projectId, commitSha) + "?per_page=" + PAGE_SIZE;
        String resolvedToken = resolveApiToken(token);
        List<GitLabChangesPayload.Change> changes = new ArrayList<>();
        Set<String> seenPaths = new HashSet<>();
        boolean promisedPage = false;
        for (int page = 1; ; page++) {
            Request request = new Request.Builder().url(endpoint + "&page=" + page)
                .header("PRIVATE-TOKEN", resolvedToken).build();
            Page<GitLabChangesPayload.Change[]> result = executePage(request, GitLabChangesPayload.Change[].class);
            if (result.body == null || (promisedPage && result.body.length == 0)) {
                throw new DomainException(DIFF_INCOMPLETE, "GitLab commit diff page is missing");
            }
            List<GitLabChangesPayload.Change> items = Arrays.asList(result.body);
            validateDiffPaths(items, DIFF_INCOMPLETE);
            for (GitLabChangesPayload.Change change : items) {
                if (!seenPaths.add(change.getOldPath() + "\0" + change.getNewPath())) {
                    throw new DomainException(DIFF_INCOMPLETE, "GitLab commit diff repeated a file");
                }
            }
            changes.addAll(items);
            promisedPage = hasNextPage(result.headers, page, DIFF_INCOMPLETE);
            if (promisedPage && items.isEmpty()) {
                throw new DomainException(DIFF_INCOMPLETE, "GitLab commit diff contains an empty intermediate page");
            }
            if (!promisedPage && (result.headers.get("X-Next-Page") != null || items.size() < PAGE_SIZE)) {
                return changes;
            }
        }
    }

    public GitLabCommitPayload getCommit(String baseUrl, Long projectId, String commitSha, String token) {
        Request request = new Request.Builder()
            .url(resolveBaseUrl(baseUrl) + "/api/v4/projects/" + projectId
                + "/repository/commits/" + encodeQueryParam(commitSha))
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        return execute(request, GitLabCommitPayload.class);
    }

    public List<GitLabCommitPayload> listReachableCommits(String baseUrl, Long projectId, String after,
                                                          int requiredCount, String token) {
        List<GitLabCommitPayload> commits = new ArrayList<GitLabCommitPayload>();
        int page = 1;
        while (commits.size() < requiredCount) {
            Request request = new Request.Builder()
                .url(resolveBaseUrl(baseUrl) + "/api/v4/projects/" + projectId
                    + "/repository/commits?ref_name=" + encodeQueryParam(after)
                    + "&per_page=100&page=" + page)
                .header("PRIVATE-TOKEN", resolveApiToken(token))
                .get()
                .build();
            GitLabCommitPayload[] response = execute(request, GitLabCommitPayload[].class);
            if (response == null) {
                throw new DomainException("PUSH_BASE_UNRESOLVED", "GitLab did not return commit ancestry");
            }
            if (response.length == 0) {
                break;
            }
            commits.addAll(Arrays.asList(response));
            if (response.length < 100) {
                break;
            }
            page++;
        }
        return commits;
    }

    public GitLabComparePayload compare(String baseUrl, Long projectId, String before, String after, String token) {
        GitLabComparePayload payload = fetchCompare(baseUrl, projectId, before, after, token);
        validateCompare(payload);
        return payload;
    }

    /** Raw comparison for engines that apply their own per-file validation. */
    public GitLabComparePayload fetchCompare(String baseUrl, Long projectId, String before, String after, String token) {
        HttpUrl url = HttpUrl.parse(resolveBaseUrl(baseUrl)
            + "/api/v4/projects/" + projectId + "/repository/compare").newBuilder()
            .addQueryParameter("from", before)
            .addQueryParameter("to", after)
            .addQueryParameter("straight", "true")
            .build();
        Request request = new Request.Builder()
            .url(url)
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        return execute(request, GitLabComparePayload.class);
    }

    private void validateCompare(GitLabComparePayload payload) {
        if (payload == null || Boolean.TRUE.equals(payload.getCompareTimeout())
            || Boolean.TRUE.equals(payload.getOverflow()) || payload.getDiffs() == null) {
            throw new DomainException(COMPARE_INCOMPLETE, "GitLab compare response is incomplete");
        }
        if (payload.getDiffs().isEmpty() && !Boolean.TRUE.equals(payload.getCompareSameRef())) {
            throw new DomainException(COMPARE_INCOMPLETE, "GitLab compare returned an unexpected empty diff");
        }
        validateDiffPaths(payload.getDiffs(), COMPARE_INCOMPLETE);
    }

    private void validateDiffPaths(List<GitLabChangesPayload.Change> diffs, String errorCode) {
        for (GitLabChangesPayload.Change diff : diffs) {
            if (diff == null || (!StringUtils.hasText(diff.getNewPath()) && !Boolean.TRUE.equals(diff.getDeletedFile()))
                || (!StringUtils.hasText(diff.getOldPath()) && (Boolean.TRUE.equals(diff.getRenamedFile())
                    || Boolean.TRUE.equals(diff.getDeletedFile())))) {
                throw new DomainException(errorCode, "GitLab diff is missing a file path");
            }
        }
    }

    public List<GitLabCommitPayload> listRepositoryCommits(
        String baseUrl,
        Long projectId,
        String branch,
        String since,
        String until,
        String token) {
        Request request = new Request.Builder()
            .url(resolveBaseUrl(baseUrl)
                + "/api/v4/projects/" + projectId
                + "/repository/commits?ref_name=" + encodeQueryParam(branch)
                + "&since=" + encodeQueryParam(since)
                + "&until=" + encodeQueryParam(until)
                + "&per_page=100")
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        GitLabCommitPayload[] response = execute(request, GitLabCommitPayload[].class);
        return Arrays.asList(response);
    }

    public List<String> listSourcePaths(String baseUrl, Long projectId, String ref, String directory,
                                        int maxPages, String token) {
        List<String> paths = new ArrayList<>();
        if (maxPages <= 0) {
            return paths;
        }
        if (ref == null || !COMMIT_SHA.matcher(ref).matches()) {
            throw new DomainException("GITLAB_REF_INVALID", "A full commit SHA is required for repository discovery");
        }
        String dir = directory == null ? "" : directory;
        if (dir.length() > 1 && dir.endsWith("/")) {
            dir = dir.substring(0, dir.length() - 1);
        }
        if (projectId == null || projectId <= 0 || (!dir.isEmpty() && !safeRepositoryPath(dir))) {
            throw new DomainException("GITLAB_PATH_INVALID", "Invalid GitLab project or source directory");
        }
        HttpUrl.Builder endpoint = HttpUrl.parse(resolveBaseUrl(baseUrl) + "/api/v4/projects/" + projectId
            + "/repository/tree").newBuilder()
            .addQueryParameter("ref", ref)
            .addQueryParameter("recursive", "true")
            .addQueryParameter("per_page", Integer.toString(PAGE_SIZE));
        if (!dir.isEmpty()) {
            endpoint.addQueryParameter("path", dir);
        }
        String prefix = dir.isEmpty() ? "" : dir + "/";
        String resolvedToken = resolveApiToken(token);
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < maxPages; index++) {
            int page = index + 1;
            Request request = new Request.Builder().url(endpoint.setQueryParameter("page", Integer.toString(page)).build())
                .header("PRIVATE-TOKEN", resolvedToken).build();
            Page<GitLabTreeEntry[]> entries = executePage(request, GitLabTreeEntry[].class);
            if (entries.body == null || entries.body.length > PAGE_SIZE) {
                throw new DomainException("GITLAB_RESPONSE_PARSE_ERROR", "Invalid GitLab repository tree page");
            }
            int previous = seen.size();
            for (GitLabTreeEntry entry : entries.body) {
                if (entry == null || !safeRepositoryPath(entry.getPath()) || !entry.getPath().startsWith(prefix)) {
                    continue;
                }
                if (seen.add(entry.getPath()) && entry.isRegularBlob()) {
                    paths.add(entry.getPath());
                }
            }
            boolean more = hasNextPage(entries.headers, page, "GITLAB_RESPONSE_PARSE_ERROR");
            if (seen.size() == previous || (!more && (entries.headers.get("X-Next-Page") != null
                || entries.body.length < PAGE_SIZE))) {
                break;
            }
        }
        return paths;
    }

    private boolean hasNextPage(Headers headers, int page, String errorCode) {
        String next = headers.get("X-Next-Page");
        if (StringUtils.hasText(next) && !Integer.toString(page + 1).equals(next.trim())) {
            throw new DomainException(errorCode, "GitLab pagination is inconsistent");
        }
        // Only use Link as a continuation signal. Never forward credentials to a supplied URL.
        return StringUtils.hasText(next) || headers.values("Link").stream().anyMatch(link -> NEXT_LINK.matcher(link).find());
    }

    private boolean safeRepositoryPath(String path) {
        if (!StringUtils.hasText(path) || UNSAFE_PATH.matcher(path).find()) {
            return false;
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part) || ".git".equalsIgnoreCase(part)) {
                return false;
            }
        }
        return true;
    }

    public String getRepositoryFileRaw(String baseUrl, Long projectId, String filePath, String ref, String token) {
        return getRepositoryFileRaw(baseUrl, projectId, filePath, ref, token, null);
    }

    public String getRepositoryFileRaw(String baseUrl, Long projectId, String filePath, String ref,
                                       String token, Integer maxBytes) {
        if (!safeRepositoryPath(filePath)) {
            throw new DomainException("GITLAB_PATH_INVALID", "Invalid GitLab repository file path");
        }
        Request request = new Request.Builder()
            .url(resolveBaseUrl(baseUrl)
                + "/api/v4/projects/" + projectId
                + "/repository/files/" + encodeProjectPath(filePath).replace("+", "%20")
                + "/raw?ref=" + encodeQueryParam(ref))
            .header("PRIVATE-TOKEN", resolveApiToken(token))
            .get()
            .build();
        return executeText(request, maxBytes);
    }

    public void createMergeRequestNote(String baseUrl, Long projectId, String mergeRequestIid,
                                       GitLabNoteRequest noteRequest, String token) {
        try {
            Request request = new Request.Builder()
                .url(resolveBaseUrl(baseUrl)
                    + "/api/v4/projects/" + projectId
                    + "/merge_requests/" + mergeRequestIid + "/notes")
                .header("PRIVATE-TOKEN", resolveApiToken(token))
                .post(RequestBody.create(objectMapper.writeValueAsString(noteRequest), JSON))
                .build();
            executeWithoutResponse(request);
        } catch (IOException ex) {
            throw new DomainException("GITLAB_REQUEST_BUILD_ERROR", "Failed to create GitLab note request");
        }
    }

    public void createCommitNote(String baseUrl, Long projectId, String commitSha,
                                 GitLabCommitNoteRequest noteRequest, String token) {
        try {
            Request request = new Request.Builder()
                .url(resolveBaseUrl(baseUrl)
                    + "/api/v4/projects/" + projectId
                    + "/repository/commits/" + commitSha + "/comments")
                .header("PRIVATE-TOKEN", resolveApiToken(token))
                .post(RequestBody.create(objectMapper.writeValueAsString(noteRequest), JSON))
                .build();
            executeWithoutResponse(request);
        } catch (IOException ex) {
            throw new DomainException("GITLAB_REQUEST_BUILD_ERROR", "Failed to create GitLab commit note request");
        }
    }

    private <T> T execute(Request request, Class<T> responseType) {
        return executePage(request, responseType).body;
    }

    private <T> Page<T> executePage(Request request, Class<T> responseType) {
        try (Response response = okHttpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new DomainException(
                    "GITLAB_API_ERROR",
                    "GitLab API request failed. url=" + request.url()
                        + ", status=" + response.code()
                );
            }
            if (response.body() == null) {
                throw new DomainException("GITLAB_EMPTY_RESPONSE", "GitLab API response body is empty");
            }
            String body = response.body().string();
            try {
                return new Page<>(objectMapper.readValue(body, responseType), response.headers());
            } catch (IOException ex) {
                throw new DomainException(
                    "GITLAB_RESPONSE_PARSE_ERROR",
                    "Failed to parse GitLab API response. url=" + request.url()
                        + ", status=" + response.code()
                );
            }
        } catch (IOException ex) {
            log.info("gitlab test error.", ex);
            throw new DomainException("GITLAB_API_ERROR", "Failed to call GitLab API");
        }
    }

    private int parseNextPage(String nextPage, String requestUrl) {
        try {
            return Integer.parseInt(nextPage.trim());
        } catch (NumberFormatException ex) {
            throw new DomainException("GITLAB_RESPONSE_PARSE_ERROR",
                "Failed to parse GitLab pagination header. url=" + requestUrl);
        }
    }

    private void executeWithoutResponse(Request request) {
        try (Response response = okHttpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new DomainException(
                    "GITLAB_API_ERROR",
                    "GitLab API request failed. url=" + request.url() + ", status=" + response.code()
                );
            }
        } catch (IOException ex) {
            log.info("gitlab test error", ex);
            throw new DomainException("GITLAB_API_ERROR", "Failed to call GitLab API");
        }
    }

    private String executeText(Request request, Integer maxBytes) {
        try (Response response = okHttpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new DomainException(
                    "GITLAB_API_ERROR",
                    "GitLab API request failed. url=" + request.url()
                        + ", status=" + response.code()
                );
            }
            if (response.body() == null) {
                throw new DomainException("GITLAB_EMPTY_RESPONSE", "GitLab API response body is empty");
            }
            if (maxBytes == null) {
                return response.body().string();
            }
            if (maxBytes <= 0 || response.body().contentLength() > maxBytes
                || response.body().source().request(maxBytes + 1L)) {
                throw new DomainException("GITLAB_FILE_TOO_LARGE", "GitLab file exceeds the snapshot byte limit");
            }
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body().bytes())).toString();
            if (text.indexOf('\0') >= 0) {
                throw new DomainException(DIFF_INCOMPLETE, "Cannot reconstruct a text patch from a binary snapshot");
            }
            return text;
        } catch (CharacterCodingException ex) {
            throw new DomainException(DIFF_INCOMPLETE, "GitLab snapshot is not UTF-8 text");
        } catch (IOException ex) {
            log.info("gitlab test error", ex);
            throw new DomainException("GITLAB_API_ERROR", "Failed to call GitLab API");
        }
    }

    private String resolveBaseUrl(String baseUrl) {
        if (!StringUtils.hasText(baseUrl)) {
            throw new DomainException("GITLAB_BASE_URL_MISSING", "GitLab base URL is required");
        }
        String origin = normalizeBaseUrl(baseUrl);
        gitLabProperties.requireTrustedOrigin(origin);
        return origin;
    }

    private String normalizeBaseUrl(String baseUrl) {
        String normalized = baseUrl.trim();
        if (!StringUtils.hasText(normalized)) {
            throw new DomainException("GITLAB_BASE_URL_MISSING", "GitLab base URL is missing");
        }
        return normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private String encodeProjectPath(String projectPath) {
        try {
            return URLEncoder.encode(projectPath, "UTF-8");
        } catch (Exception ex) {
            throw new DomainException("PROJECT_PATH_ENCODE_ERROR", "Failed to encode GitLab project path");
        }
    }

    private String encodeQueryParam(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception ex) {
            throw new DomainException("QUERY_PARAM_ENCODE_ERROR", "Failed to encode GitLab query parameter");
        }
    }

    static String resolveApiToken(String token) {
        if (!StringUtils.hasText(token)) {
            throw new DomainException("GITLAB_TOKEN_REQUIRED", "GitLab token is required");
        }
        if (!token.trim().matches("[!-~]+") || token.trim().length() > 255) {
            throw new DomainException("GITLAB_TOKEN_INVALID", "GitLab Access Token 格式无效。");
        }
        return token.trim();
    }

    static OkHttpClient buildClient(GitLabProperties gitLabProperties) {
        int connectTimeoutMs = gitLabProperties.getConnectTimeoutMs() <= 0 ? 5000 : gitLabProperties.getConnectTimeoutMs();
        int readTimeoutMs = gitLabProperties.getReadTimeoutMs() <= 0 ? 15000 : gitLabProperties.getReadTimeoutMs();
        return new OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build();
    }

    private static class Page<T> {
        private final T body;
        private final Headers headers;

        private Page(T body, Headers headers) {
            this.body = body;
            this.headers = headers;
        }
    }
}
