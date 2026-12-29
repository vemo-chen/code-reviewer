package com.vemo.codereview.common.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "code-reviewer.app")
public class AppProperties {

    private Async async = new Async();
    private ReviewWorker reviewWorker = new ReviewWorker();
    private ReviewContext reviewContext = new ReviewContext();
    private String platformUrl = "http://10.12.8.132:5173/reviews";

    public String getPlatformUrl() {
        return platformUrl;
    }

    public void setPlatformUrl(String platformUrl) {
        this.platformUrl = platformUrl;
    }

    public Async getAsync() {
        return async;
    }

    public void setAsync(Async async) {
        this.async = async;
    }

    public ReviewWorker getReviewWorker() {
        return reviewWorker;
    }

    public void setReviewWorker(ReviewWorker reviewWorker) {
        this.reviewWorker = reviewWorker;
    }

    public ReviewContext getReviewContext() {
        return reviewContext;
    }

    public void setReviewContext(ReviewContext reviewContext) {
        this.reviewContext = reviewContext;
    }

    public static class Async {
        private int corePoolSize = 8;
        private int maxPoolSize = 16;
        private int queueCapacity = 200;
        private String threadNamePrefix = "review-worker-";

        public int getCorePoolSize() {
            return corePoolSize;
        }

        public void setCorePoolSize(int corePoolSize) {
            this.corePoolSize = corePoolSize;
        }

        public int getMaxPoolSize() {
            return maxPoolSize;
        }

        public void setMaxPoolSize(int maxPoolSize) {
            this.maxPoolSize = maxPoolSize;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }

        public String getThreadNamePrefix() {
            return threadNamePrefix;
        }

        public void setThreadNamePrefix(String threadNamePrefix) {
            this.threadNamePrefix = threadNamePrefix;
        }
    }

    public static class ReviewWorker {
        private boolean enabled = true;
        private int workerCount = 8;
        private long idleSleepMs = 5000L;
        private long errorSleepMs = 10000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getWorkerCount() {
            return workerCount;
        }

        public void setWorkerCount(int workerCount) {
            this.workerCount = workerCount;
        }

        public long getIdleSleepMs() {
            return idleSleepMs;
        }

        public void setIdleSleepMs(long idleSleepMs) {
            this.idleSleepMs = idleSleepMs;
        }

        public long getErrorSleepMs() {
            return errorSleepMs;
        }

        public void setErrorSleepMs(long errorSleepMs) {
            this.errorSleepMs = errorSleepMs;
        }
    }

    @Getter
    @Setter
    public static class ReviewOutputLimits {
        private int plan = 1024;
        private int review = 6144;
        private int omission = 4608;
        private int path = 3072;
        private int verify = 4096;
        private int recheck = 2048;
    }

    public static class ReviewContext {
        private int maxFiles = 20;
        private int maxFileBytes = 204800;
        private int maxRequestBodyBytes = 4194304;
        private int maxBatchInputTokens = 24000;
        private List<Long> investigationProjectIds = new ArrayList<>();
        private int maxInvestigationFiles = 32;
        private int maxExtraModelCalls = 32;
        private boolean omissionReviewEnabled = true;
        private boolean pathReviewEnabled = true;
        private final ReviewOutputLimits outputLimits = new ReviewOutputLimits();
        private Map<Long, List<String>> relatedSourcePaths = new LinkedHashMap<>();
        private int defaultContextLines = 30;
        private int highRiskContextLines = 60;
        private int maxSnippetsPerFile = 5;

        public int getMaxFiles() {
            return maxFiles;
        }

        public void setMaxFiles(int maxFiles) {
            this.maxFiles = maxFiles;
        }

        public int getMaxFileBytes() {
            return maxFileBytes;
        }

        public void setMaxFileBytes(int maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }

        public Map<Long, List<String>> getRelatedSourcePaths() {
            return relatedSourcePaths;
        }

        public void setRelatedSourcePaths(Map<Long, List<String>> relatedSourcePaths) {
            this.relatedSourcePaths = relatedSourcePaths;
        }

        public List<Long> getInvestigationProjectIds() {
            return investigationProjectIds;
        }

        public void setInvestigationProjectIds(List<Long> investigationProjectIds) {
            this.investigationProjectIds = investigationProjectIds;
        }

        public int getMaxExtraModelCalls() {
            return maxExtraModelCalls;
        }

        public void setMaxExtraModelCalls(int maxExtraModelCalls) {
            this.maxExtraModelCalls = maxExtraModelCalls;
        }

        public boolean isOmissionReviewEnabled() {
            return omissionReviewEnabled;
        }

        public void setOmissionReviewEnabled(boolean omissionReviewEnabled) {
            this.omissionReviewEnabled = omissionReviewEnabled;
        }

        public boolean isPathReviewEnabled() {
            return pathReviewEnabled;
        }

        public void setPathReviewEnabled(boolean pathReviewEnabled) {
            this.pathReviewEnabled = pathReviewEnabled;
        }

        public ReviewOutputLimits getOutputLimits() {
            return outputLimits;
        }

        public int getMaxInvestigationFiles() {
            return maxInvestigationFiles;
        }

        public void setMaxInvestigationFiles(int maxInvestigationFiles) {
            this.maxInvestigationFiles = maxInvestigationFiles;
        }

        public int getMaxBatchInputTokens() {
            return maxBatchInputTokens;
        }

        public void setMaxBatchInputTokens(int maxBatchInputTokens) {
            this.maxBatchInputTokens = maxBatchInputTokens;
        }

        public int getMaxRequestBodyBytes() {
            return maxRequestBodyBytes;
        }

        public void setMaxRequestBodyBytes(int maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
        }

        public int getDefaultContextLines() {
            return defaultContextLines;
        }

        public void setDefaultContextLines(int defaultContextLines) {
            this.defaultContextLines = defaultContextLines;
        }

        public int getHighRiskContextLines() {
            return highRiskContextLines;
        }

        public void setHighRiskContextLines(int highRiskContextLines) {
            this.highRiskContextLines = highRiskContextLines;
        }

        public int getMaxSnippetsPerFile() {
            return maxSnippetsPerFile;
        }

        public void setMaxSnippetsPerFile(int maxSnippetsPerFile) {
            this.maxSnippetsPerFile = maxSnippetsPerFile;
        }
    }
}
