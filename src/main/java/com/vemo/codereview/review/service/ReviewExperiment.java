package com.vemo.codereview.review.service;

/** Process-local switches for paired offline replays. Never read options from repository or model input. */
final class ReviewExperiment {
    private ReviewExperiment() {}

    static boolean deletionMapping() { return enabled("deletionMapping"); }
    static boolean counterEvidence() { return enabled("counterEvidence"); }
    static boolean pathTargets() { return enabled("pathTargets"); }
    static boolean lifecycle() { return enabled("lifecycle"); }
    static boolean relatedPrompt() { return enabled("relatedPrompt"); }
    static boolean relatedMethods() { return enabled("relatedMethods"); }
    static boolean baselineDisplay() { return enabled("baselineDisplay"); }
    static boolean baselineRepair() { return enabled("baselineRepair"); }

    static boolean cleanReview() { return enabled("cleanReview"); }
    static boolean focusedGap() { return enabled("focusedGap"); }
    static boolean recovery() { return enabled("recovery"); }
    static boolean claimFocus() { return enabled("claimFocus"); }
    static boolean anchorPrecision() { return enabled("anchorPrecision"); }
    static boolean onDemand() { return enabled("onDemand"); }

    static boolean baselineChain() { return enabled("baselineChain"); }
    static boolean outcomeCheck() { return enabled("outcomeCheck"); }
    static boolean evidenceAnchor() { return enabled("evidenceAnchor"); }
    static boolean valueWindow() { return enabled("valueWindow"); }
    static boolean genericGap() { return enabled("genericGap"); }
    static boolean appeal() { return enabled("appeal"); }

    private static boolean enabled(String name) {
        return !"false".equalsIgnoreCase(System.getProperty("review.experiment." + name));
    }
}
