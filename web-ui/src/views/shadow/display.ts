import type { Comparison, ShadowStatus } from "../../api/shadow";

export const statusText: Record<ShadowStatus, string> = {
  PENDING: "待执行",
  RUNNING: "执行中",
  SUCCESS: "成功",
  FAILED: "失败",
  SKIPPED: "已跳过",
  CANCELED: "已取消"
};

const numberFormat = new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 2 });

export function number(value: number | null | undefined) {
  return value == null ? "—" : numberFormat.format(value);
}

export function duration(ms: number | null) {
  if (ms == null) return "—";
  return ms < 1000 ? `${number(ms)} ms` : `${number(ms / 1000)} s`;
}

export function differenceLabel(original: number | null, shadow: number | null) {
  if (original == null || shadow == null || original === 0) return "—";
  const percent = (shadow - original) / original * 100;
  return `${percent > 0 ? "+" : ""}${number(percent)}%`;
}

export function validRate(value: number | null | undefined): value is number {
  return value != null && Number.isInteger(value) && value >= 1 && value <= 100;
}

export function result(issues: number | null, score: number | null) {
  const count = issues == null ? "—" : number(issues) + " 项";
  return score == null ? count : count + " / " + number(score) + " 分";
}

export function distribution(row: Comparison) {
  if (row.errorMessage || row.status !== "SUCCESS") return row.errorMessage || "暂无对比";
  const groups = ["共同 " + number(row.commonCount), "仅 V1 " + number(row.originalOnlyCount), "仅 V2 " + number(row.shadowOnlyCount)];
  if (row.pendingCount) groups.push("待确认 " + number(row.pendingCount));
  return groups.join(" · ");
}
