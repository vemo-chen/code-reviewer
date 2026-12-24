package com.vemo.codereview.review.service;

import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import java.util.Objects;

/** Recheck each destination independently after verifying the current branch owner. */
public final class ReviewOutputPolicy {

    private ReviewOutputPolicy() {
    }

    public static boolean canPublishGitLab(ProjectProfileEntity snapshot, ProjectProfileEntity current) {
        return sameProject(snapshot, current)
            && Boolean.TRUE.equals(snapshot.getGitlabNoteEnabled()) && Boolean.TRUE.equals(current.getGitlabNoteEnabled())
            && Objects.equals(snapshot.getGitlabWebhookToken(), current.getGitlabWebhookToken());
    }

    public static boolean canNotifyWeCom(ProjectProfileEntity snapshot, ProjectProfileEntity current) {
        return sameProject(snapshot, current)
            && Boolean.TRUE.equals(snapshot.getWecomNotifyEnabled()) && Boolean.TRUE.equals(current.getWecomNotifyEnabled())
            && Objects.equals(snapshot.getWecomWebhookUrl(), current.getWecomWebhookUrl());
    }

    private static boolean sameProject(ProjectProfileEntity snapshot, ProjectProfileEntity current) {
        return snapshot != null && current != null && Boolean.TRUE.equals(current.getActive())
            && Objects.equals(snapshot.getId(), current.getId())
            && Objects.equals(snapshot.getGitlabProjectId(), current.getGitlabProjectId())
            && Objects.equals(snapshot.getGitlabProjectUrl(), current.getGitlabProjectUrl());
    }
}
