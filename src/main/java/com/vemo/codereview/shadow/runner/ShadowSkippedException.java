package com.vemo.codereview.shadow.runner;

/** Permanent comparison failure. The message is visible to the project owner. */
public final class ShadowSkippedException extends RuntimeException {
    public ShadowSkippedException(String message) {
        super(message);
    }
}
