import axios from "axios";
import http from "./http";
import type { ReviewReportData } from "./reviewReport";

export interface ProjectRef {
  projectId: number;
  projectName: string;
  roundNo: number;
}

export interface ShadowAccess {
  visible: boolean;
  admin: boolean;
  projects: ProjectRef[];
}

export interface ShadowProject extends ProjectRef {
  ownerName: string | null;
  active: boolean;
  sampleRate: number;
  enabled: boolean;
  enabledAt: string | null;
}

export type ShadowStatus = "PENDING" | "RUNNING" | "SUCCESS" | "FAILED" | "SKIPPED" | "CANCELED";

export interface Comparison extends ProjectRef {
  id: number;
  originalTaskId: number;
  originalResultId: number;
  taskType: string;
  targetId: string;
  targetTitle: string | null;
  submitBranch: string | null;
  operatorName: string | null;
  headSha: string | null;
  baseSha: string | null;
  engineVersion: string | null;
  modelName: string | null;
  status: ShadowStatus;
  originalFinishedAt: string | null;
  createdAt: string;
  finishedAt: string | null;
  originalScore: number | null;
  shadowScore: number | null;
  originalIssueCount: number | null;
  shadowIssueCount: number | null;
  originalTokens: number | null;
  shadowTokens: number | null;
  originalLatencyMs: number | null;
  shadowLatencyMs: number | null;
  retryCount: number;
  nextRetryAt: string | null;
  errorMessage: string | null;
}

export interface ComparisonDetail extends Comparison {
  original: ReviewReportData | null;
  shadow: ReviewReportData | null;
}

export interface SideStat {
  issueCount: number;
  totalTokens: number | null;
  avgScore: number | null;
  avgTokens: number | null;
  avgLatencyMs: number | null;
}

interface PairedStats {
  total: number;
  success: number;
  original: SideStat;
  shadow: SideStat;
}

export interface ShadowStats extends PairedStats {
  pending: number;
  running: number;
  failed: number;
  skipped: number;
  canceled: number;
  projects: (PairedStats & Pick<ProjectRef, "projectId" | "projectName">)[];
}

export interface DateFilter {
  projectId?: number;
  startDate?: string;
  endDate?: string;
}

interface ComparisonFilter extends DateFilter {
  status?: ShadowStatus;
  keyword?: string;
  pageNo: number;
  pageSize: number;
}

interface Page {
  records: Comparison[];
  total: number;
}

// This optional menu probe also runs on normal pages. Its 401 must never trigger the global logout interceptor.
export const fetchShadowAccess = (token: string) =>
  axios.get<{ data: ShadowAccess }>("/api/shadow/access", {
    headers: { Authorization: `Bearer ${token}` },
    timeout: 5000
  });

export const fetchComparisons = (params: ComparisonFilter, signal: AbortSignal) =>
  http.get<{ data: Page }>("/shadow/comparisons", { params, signal });

export const fetchComparison = (id: number, signal: AbortSignal) =>
  http.get<{ data: ComparisonDetail }>(`/shadow/comparisons/${id}`, { params: { view: "reports" }, signal });

export const fetchShadowStats = (params: DateFilter, signal: AbortSignal) =>
  http.get<{ data: ShadowStats }>("/shadow/stats", { params, signal });

export const fetchShadowProjects = (signal: AbortSignal) =>
  http.get<{ data: ShadowProject[] }>("/shadow/projects", { signal });

export const saveShadowProject = (id: number, payload: Pick<ShadowProject, "enabled" | "sampleRate">) =>
  http.put(`/shadow/projects/${id}`, payload);
