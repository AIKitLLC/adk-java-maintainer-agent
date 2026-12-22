/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.adkmaintainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Enforces strict fork-only PR review &amp; auto-merge governance for {@code AIKitLLC/adk-java}.
 *
 * <p>Hard invariants:
 * <ul>
 *   <li>Upstream {@code google/adk-java} is permanently prohibited from automated writes or merges.</li>
 *   <li>Only branches matching {@code auto/arcade-*} or {@code auto/fix-*} on {@code AIKitLLC/adk-java}
 *       are eligible for internal auto-merge.</li>
 *   <li>100% of all 12 Vital + 2 Extended Blocking + 2 Custom ADK gates must pass.</li>
 *   <li>Any upstream action always requires explicit owner ({@code tuannx}) approval.</li>
 * </ul>
 */
public final class ForkPrReviewMergeAgent {

    public static final String UPSTREAM_REPO = "google/adk-java";
    public static final String FORK_REPO = "AIKitLLC/adk-java";
    public static final String UPSTREAM_APPROVER = "tuannx";
    public static final List<String> ALLOWED_AUTO_MERGE_PREFIXES = List.of("auto/arcade-", "auto/fix-");

    private final GateEvaluator gateEvaluator;

    public ForkPrReviewMergeAgent() {
        this(new GateEvaluator());
    }

    public ForkPrReviewMergeAgent(GateEvaluator gateEvaluator) {
        this.gateEvaluator = gateEvaluator;
    }

    public record MergeDecision(
            String targetRepo,
            String branchName,
            boolean autoMergeAllowed,
            boolean requiresOwnerApproval,
            String approver,
            GateEvaluator.GateEvaluationSummary gateSummary,
            List<String> reasons
    ) {}

    public MergeDecision evaluate(String targetRepo, String branchName, Map<String, Boolean> gateResults) {
        String repo = targetRepo == null ? "" : targetRepo.trim();
        String branch = branchName == null ? "" : branchName.trim();
        GateEvaluator.GateEvaluationSummary summary = gateEvaluator.evaluate(gateResults);
        List<String> reasons = new ArrayList<>();

        if (repo.equalsIgnoreCase(UPSTREAM_REPO)) {
            reasons.add("Upstream repository '" + UPSTREAM_REPO + "' is 100% read-only; requires explicit " + UPSTREAM_APPROVER + " approval");
            return new MergeDecision(repo, branch, false, true, UPSTREAM_APPROVER, summary, List.copyOf(reasons));
        }
        if (!repo.equalsIgnoreCase(FORK_REPO)) {
            reasons.add("Target repository '" + repo + "' is not registered fork '" + FORK_REPO + "'");
            return new MergeDecision(repo, branch, false, true, UPSTREAM_APPROVER, summary, List.copyOf(reasons));
        }
        boolean allowedBranch = ALLOWED_AUTO_MERGE_PREFIXES.stream()
                .anyMatch(prefix -> branch.startsWith(prefix) && branch.length() > prefix.length());
        if (!allowedBranch) {
            reasons.add("Branch '" + branch + "' does not match allowed auto-merge prefixes " + ALLOWED_AUTO_MERGE_PREFIXES);
        }
        if (!summary.allRequiredPassed()) {
            reasons.add("Failed required gate(s): " + String.join(", ", summary.failedGates()));
        }

        boolean allowed = allowedBranch && summary.allRequiredPassed();
        if (allowed) {
            reasons.add("Eligible for fork-only auto-merge on " + FORK_REPO + " ("
                    + summary.vitalPassed() + "/" + summary.vitalTotal() + " vital, "
                    + summary.extendedPassed() + "/" + summary.extendedTotal() + " extended, "
                    + summary.customPassed() + "/" + summary.customTotal() + " custom)");
        }
        return new MergeDecision(repo, branch, allowed, !allowed, UPSTREAM_APPROVER, summary, List.copyOf(reasons));
    }
}
