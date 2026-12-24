import { parseBranches } from "./projectBranches";

export interface ProjectItem {
  id: number; projectName: string; sourcePlatform: string; gitlabProjectId: number | null; gitlabProjectUrl: string; apiTokenConfigured: boolean;
  reviewBranches?: string | null;
  excludedReviewBranches?: string | null;
  ownerUserId?: number | null; templateId?: number | null; templateName?: string | null; supportedFileExtensions?: string | null; llmModelId?: number | null; aiReviewEnabled: boolean; reviewContextEnabled?: boolean; gitlabNoteEnabled: boolean; wecomNotifyEnabled: boolean;
  wecomWebhookConfigured: boolean; promptContent: string; active: boolean; updatedAt: string | null;
}
export const normalizeUserIds = (value: number[] | undefined | null) => Array.from(new Set((value || []).filter((item) => typeof item === "number" && Number.isFinite(item))));

// Copy only editable fields. Credentials are write-only, even when reopening the same project.
export function projectFormValues(project?: ProjectItem, members: number[] = []) {
  const ownerUserId = project?.ownerUserId ?? null;
  const memberUserIds = normalizeUserIds(members);
  if (ownerUserId && !memberUserIds.includes(ownerUserId)) memberUserIds.push(ownerUserId);
  return {
    id: project?.id,
    projectName: project?.projectName || "",
    sourcePlatform: project?.sourcePlatform || "gitlab",
    gitlabProjectUrl: project?.gitlabProjectUrl || "",
    gitlabWebhookToken: "",
    repositoryWebhookSecret: "",
    wecomWebhookUrl: "",
    reviewBranches: parseBranches(project?.reviewBranches),
    excludedReviewBranches: parseBranches(project?.excludedReviewBranches),
    ownerUserId,
    memberUserIds,
    templateId: project?.templateId ?? null,
    supportedFileExtensions: project?.supportedFileExtensions || "",
    llmModelId: project?.llmModelId ?? null,
    aiReviewEnabled: project ? Boolean(project.aiReviewEnabled) : true,
    reviewContextEnabled: project?.reviewContextEnabled !== false,
    gitlabNoteEnabled: project ? Boolean(project.gitlabNoteEnabled) : true,
    wecomNotifyEnabled: Boolean(project?.wecomNotifyEnabled),
    promptContent: project?.promptContent || "",
    active: project?.active !== false
  };
}

/** Each opening owns its requests, even when the same project or GitLab URL is reopened. */
export function createProjectDrawer() {
  let active: ReturnType<typeof open> | undefined;

  function open(projectId?: number) {
    let branches = 0;
    let test = 0;
    const session = {
      projectId,
      isCurrent: (): boolean => active === session,
      startBranches() {
        const request = ++branches;
        return (): boolean => session.isCurrent() && request === branches;
      },
      startTest() {
        const request = ++test;
        return (): boolean => session.isCurrent() && request === test;
      },
      invalidateGitLab() {
        branches++;
        test++;
      }
    };
    active = session;
    return session;
  }

  return { open, current: () => active, close: () => { active = undefined; } };
}
