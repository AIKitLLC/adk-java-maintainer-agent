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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * CLI runner executing the 40-turn KV-prefix cache simulation, computing the 20-Vital scorecard,
 * enforcing the monotonic ratchet gate (`--enforce-ratchet --min-cache-rate=95.0`), and rendering
 * deterministic JSON + Markdown summary reports for GitHub Actions.
 */
public final class VitalsSimulationRunner {

    private VitalsSimulationRunner() {}

    public static void main(String[] args) throws Exception {
        Path baselinePath = Path.of("triage-state/vitals-baseline.json");
        Path outputPath = null;
        Path summaryMdPath = null;
        double minCacheRate = VitalsScorecard.DEFAULT_MIN_CACHE_RATE_PCT;
        double ciCacheRate = 100.0;
        boolean enforceRatchet = false;
        int turns = 40;
        String commitSha = System.getenv().getOrDefault("GITHUB_SHA", "local");
        String runLabel = "wave-5-adk-java";

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--enforce-ratchet".equals(arg)) {
                enforceRatchet = true;
            } else if (arg.startsWith("--baseline=")) {
                baselinePath = Path.of(arg.substring("--baseline=".length()));
            } else if ("--baseline".equals(arg) && i + 1 < args.length) {
                baselinePath = Path.of(args[++i]);
            } else if (arg.startsWith("--output=")) {
                outputPath = Path.of(arg.substring("--output=".length()));
            } else if ("--output".equals(arg) && i + 1 < args.length) {
                outputPath = Path.of(args[++i]);
            } else if (arg.startsWith("--summary-md=")) {
                summaryMdPath = Path.of(arg.substring("--summary-md=".length()));
            } else if ("--summary-md".equals(arg) && i + 1 < args.length) {
                summaryMdPath = Path.of(args[++i]);
            } else if (arg.startsWith("--min-cache-rate=")) {
                minCacheRate = Double.parseDouble(arg.substring("--min-cache-rate=".length()));
            } else if ("--min-cache-rate".equals(arg) && i + 1 < args.length) {
                minCacheRate = Double.parseDouble(args[++i]);
            } else if (arg.startsWith("--ci-cache-rate=")) {
                ciCacheRate = Double.parseDouble(arg.substring("--ci-cache-rate=".length()));
            } else if (arg.startsWith("--turns=")) {
                turns = Integer.parseInt(arg.substring("--turns=".length()));
            } else if (arg.startsWith("--label=")) {
                runLabel = arg.substring("--label=".length());
            } else if (arg.startsWith("--sha=")) {
                commitSha = arg.substring("--sha=".length());
            } else {
                System.err.println("Unknown option: " + arg);
                System.exit(2);
            }
        }

        double kvHitRate = VitalsScorecard.simulatePrefixCacheHitRate(turns);
        VitalsScorecard.Scorecard rawCandidate = VitalsScorecard.buildCandidate(runLabel, commitSha, kvHitRate, ciCacheRate);

        VitalsScorecard.RatchetResult ratchet = null;
        if (Files.isRegularFile(baselinePath)) {
            VitalsScorecard.Scorecard baseline = VitalsScorecard.parseScorecard(
                    Files.readString(baselinePath, StandardCharsets.UTF_8));
            ratchet = VitalsScorecard.evaluateRatchet(baseline, rawCandidate, minCacheRate);
        }

        VitalsScorecard.Scorecard finalScorecard = new VitalsScorecard.Scorecard(
                rawCandidate.schemaVersion(),
                rawCandidate.runLabel(),
                rawCandidate.commitSha(),
                rawCandidate.timestamp(),
                rawCandidate.compositeScore(),
                rawCandidate.kvPrefixCacheHitRatePct(),
                rawCandidate.axisScores(),
                rawCandidate.levelScores(),
                rawCandidate.vitals(),
                ratchet
        );

        String json = VitalsScorecard.toJson(finalScorecard);
        String md = VitalsScorecard.toMarkdown(finalScorecard, minCacheRate);

        if (outputPath != null) {
            Path parent = outputPath.toAbsolutePath().normalize().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outputPath, json, StandardCharsets.UTF_8);
        }
        if (summaryMdPath != null) {
            Path parent = summaryMdPath.toAbsolutePath().normalize().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String existing = Files.exists(summaryMdPath) ? Files.readString(summaryMdPath, StandardCharsets.UTF_8) : "";
            Files.writeString(summaryMdPath, existing + md, StandardCharsets.UTF_8);
        }

        System.out.println(md);

        if (enforceRatchet && ratchet != null && !ratchet.passed()) {
            System.err.println("VITALS RATCHET FAILED: " + String.join("; ", ratchet.violations()));
            System.exit(1);
        }
    }
}
