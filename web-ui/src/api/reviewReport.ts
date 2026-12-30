export interface ReviewReportComment {
  id?: number | string | null;
  filePath?: string | null;
  lineNo?: number | null;
  severity?: string | null;
  category?: string | null;
  message?: string | null;
  suggestion?: string | null;
  currentCode?: string | null;
  suggestedCode?: string | null;
  codeStartLine?: number | null;
  codeEndLine?: number | null;
  evidenceType?: string | null;
  confidence?: string | null;
}

export interface ReviewReportData {
  status: string;
  riskLevel?: string | null;
  finalScore?: number | null;
  suggestedScore?: number | null;
  deductionScore?: number | null;
  summary?: string | null;
  briefSummary?: string | null;
  scoreReason?: string | null;
  advice?: string | null;
  comments: readonly ReviewReportComment[];
}
